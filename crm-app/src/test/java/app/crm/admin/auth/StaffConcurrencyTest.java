package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import app.crm.admin.api.AdminContext;
import app.crm.common.error.BizException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * 真并发（PR #12 测试审查 🟡1、🟡2、🟢2）：两个线程用 CountDownLatch 同时发请求，经过完整的接口（拦截器、事务、错误处理）。
 * 为了让两个请求一定"同时"走到加锁那一步，测试先用另一条数据库连接锁住它们都要锁的那一行（"闸门"），两个请求都排上队后再放开：
 * 这样锁顺序不对、少加锁的写法每次都能暴露出来，而不是碰运气。闸门放开后两个请求谁先谁后不固定，断言只看不变量和返回码集合。
 * "都排上队"不靠睡一会儿：轮询 performance_schema.data_lock_waits，看到两个事务都在等锁（或者第二个根本不用等锁、已经做完）才放开闸门
 * （PR #13 测试审查 🟡4：原来第二个请求靠等 1.5 秒，慢机器上可能变成假并发）。运行账号没有这张表的权限，用迁移账号读
 * （scripts/ci-db-accounts.sh 只给了它 data_lock_waits 的 SELECT；只在 CI 和本机测试库这样建，服务器上不这样建）。
 */
class StaffConcurrencyTest extends AdminTestSupport {

  @Autowired
  DataSource dataSource;
  @Autowired
  StaffService staffService;
  @Autowired
  org.springframework.core.env.Environment env;

  final ExecutorService pool = Executors.newFixedThreadPool(2);
  final List<Long> disabledOthers = new ArrayList<>();

  @AfterEach
  void tearDown() {
    pool.shutdownNow();
    for (long o : disabledOthers) jdbc.update("UPDATE staff SET status = 'ACTIVE' WHERE id = ?", o);
    disabledOthers.clear();
  }

  long count(String sql, Object... args) {
    return jdbc.queryForObject(sql, Long.class, args);
  }

  Map<String, Object> req(Object... kv) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
    m.putIfAbsent("reason", "并发测试");
    m.putIfAbsent("confirm", true);
    return m;
  }

  /** 在职超管只留这两个（别的用例留下的先停掉，用完恢复） */
  void onlySuperAdmins(long a, long b) {
    List<Long> others = jdbc.queryForList("SELECT s.id FROM staff s JOIN role r ON r.id = s.role_id WHERE r.code = 'sa' AND s.status = 'ACTIVE' AND s.id NOT IN (?, ?)",
        Long.class, a, b);
    for (long o : others) jdbc.update("UPDATE staff SET status = 'DISABLED' WHERE id = ?", o);
    disabledOthers.addAll(others);
  }

  long activeSuperAdmins() {
    return count("SELECT COUNT(*) FROM staff s JOIN role r ON r.id = s.role_id WHERE r.code = 'sa' AND s.status = 'ACTIVE'");
  }

  /** 现在有几个事务在等行锁 */
  long lockWaits() throws java.sql.SQLException {
    try (Connection c = java.sql.DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url"), env.getRequiredProperty("spring.flyway.user"),
        env.getProperty("spring.flyway.password", ""));
        java.sql.Statement st = c.createStatement();
        java.sql.ResultSet rs = st.executeQuery("SELECT COUNT(DISTINCT REQUESTING_ENGINE_TRANSACTION_ID) FROM performance_schema.data_lock_waits")) {
      rs.next();
      return rs.getLong(1);
    }
  }

  /**
   * 等到"在等锁的事务 + done 里已经做完的任务"至少 n 个（第二个请求不用等锁就做完了也算到位：那说明它根本不和第一个争锁）。
   * 20 秒没到位就失败：没排上队就不是真并发，测不出锁顺序。
   */
  void awaitQueued(int n, String what, Future<?>... done) throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (true) {
      long waiting = lockWaits();
      long finished = java.util.Arrays.stream(done).filter(Future::isDone).count();
      if (waiting + finished >= n) return;
      if (System.nanoTime() > end) throw new AssertionError(what + "：20 秒内没排上队（在等锁的事务 " + waiting + " 个，做完的 " + finished + " 个）");
      Thread.sleep(20);
    }
  }

  /** 闸门：用另一条连接先拿住两个请求都要的锁 */
  interface Gate {
    void hold(Connection c) throws Exception;
  }

  /** 一个请求的结果：状态码 + 错误码（成功时是 OK） */
  record Res(int status, String code) {
    @Override
    public String toString() {
      return status + " " + code;
    }
  }

  static Res res(MvcResult r) throws Exception {
    int st = r.getResponse().getStatus();
    if (st == 200) return new Res(200, "OK");
    JsonNode b = body(r);
    return new Res(st, b.path("code").asString());
  }

  /**
   * 用另一条连接锁住 gateSql 选中的行（闸门），同时发出两个请求；first 先发、等它排上队再发 second（两个请求的入队顺序固定），
   * 都排上队后放开闸门，返回两个结果（按 first、second 的顺序）。
   */
  List<Res> race(String gateSql, Object gateArg, Callable<MvcResult> first, Callable<MvcResult> second) throws Exception {
    return race(gateSql, List.of(gateArg), first, second);
  }

  List<Res> race(String gateSql, List<?> gateArgs, Callable<MvcResult> first, Callable<MvcResult> second) throws Exception {
    return race(c -> {
      try (PreparedStatement ps = c.prepareStatement(gateSql)) {
        for (int i = 0; i < gateArgs.size(); i++) ps.setObject(i + 1, gateArgs.get(i));
        ps.execute();
      }
    }, first, second);
  }

  /** 闸门是任意语句（例如插一行占住唯一键）；放开时回滚，闸门做的事不留下 */
  List<Res> race(Gate g, Callable<MvcResult> first, Callable<MvcResult> second) throws Exception {
    try (Connection gate = dataSource.getConnection()) {
      gate.setAutoCommit(false);
      g.hold(gate);
      Future<MvcResult> f1 = pool.submit(first);
      awaitQueued(1, "第一个请求等闸门");
      assertThat(f1.isDone()).as("闸门没放开时第一个请求应该在排队等锁").isFalse();
      Future<MvcResult> f2 = pool.submit(second);
      awaitQueued(2, "第二个请求排在第一个后面（或不用等锁已经做完）", f2);
      assertThat(f1.isDone()).as("闸门没放开时第一个请求应该还在排队").isFalse();
      gate.rollback();
      return List.of(res(f1.get(30, TimeUnit.SECONDS)), res(f2.get(30, TimeUnit.SECONDS)));
    }
  }

  /** 两个超管同时对调：A 对 B、B 对 A 做同一件事（禁用 / 改成别的角色） */
  List<Res> swap(String action, Map<String, Object> body) throws Exception {
    Staff a = staff("sa", "SA-A");
    Staff b = staff("sa", "SA-B");
    onlySuperAdmins(a.id(), b.id());
    Cookie ca = login(a, OFFICE_IP);
    Cookie cb = login(b, OFFICE_IP);
    assertThat(activeSuperAdmins()).isEqualTo(2);
    long audits = count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'staff' AND object_id IN (?, ?)", String.valueOf(a.id()), String.valueOf(b.id()));
    // 闸门锁"超管"角色这一行：锁在职超管（JOIN role）、锁一个超管员工（JOIN 他的角色）都要经过它
    List<Res> r = race("SELECT id FROM role WHERE code = ? FOR UPDATE", "sa",
        () -> postJson("/api/admin/staff/" + b.id() + "/" + action, OFFICE_IP, body, ca).andReturn(),
        () -> postJson("/api/admin/staff/" + a.id() + "/" + action, OFFICE_IP, body, cb).andReturn());
    // 不变量：至少一个在职超管；没有 500；一个成功、另一个是"最后一个超管"（锁顺序一致时不会死锁，不该出现死锁兜底的 STATE_CHANGED）
    assertThat(activeSuperAdmins()).as("至少一个在职超管（结果 %s）", r).isEqualTo(1);
    assertThat(r).as("两个请求都不是 500").noneMatch(x -> x.status() >= 500);
    assertThat(r).as("一个成功、一个被拒为最后一个超管").containsExactlyInAnyOrder(new Res(200, "OK"), new Res(409, "LAST_SUPER_ADMIN"));
    // 只记了成功那一次的审计
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'staff' AND object_id IN (?, ?)", String.valueOf(a.id()), String.valueOf(b.id())))
        .isEqualTo(audits + 1);
    return r;
  }

  @Test
  @DisplayName("🟡1 两个超管同时互相禁用（A 禁 B、B 禁 A，在职超管只有他们俩）：不死锁、没有 500；一个成功、另一个 409 最后一个超管，剩一个在职超管")
  void 两个超管同时互相禁用() throws Exception {
    swap("disable", req("reason", "互相禁用"));
  }

  /** 直接调服务层（不经过接口）：返回成功 OK、业务拒绝的错误码，或别的异常的类名 */
  static String outcome(Future<?> f) throws Exception {
    try {
      f.get(30, TimeUnit.SECONDS);
      return "OK";
    } catch (java.util.concurrent.ExecutionException e) {
      return e.getCause() instanceof BizException b ? b.code() : e.getCause().getClass().getSimpleName();
    }
  }

  static AdminContext saCtx(Staff s) {
    return new AdminContext(s.id(), s.name(), s.email(), "sa", java.util.Set.of(), OFFICE_IP, "h", false);
  }

  @Test
  @DisplayName("🟡1 两个超管同时把对方改成别的角色（服务层，在职超管只有他们俩）：不死锁；一个成功、另一个 409 最后一个超管，剩一个在职超管")
  void 两个超管同时互相改角色() throws Exception {
    // 走接口时第二个请求的登录校验会排在第一个请求锁住的员工行后面，两个改角色碰不到一起；这里直接调服务层，让两个事务真的同时争锁
    Staff a = staff("sa", "SA-A");
    Staff b = staff("sa", "SA-B");
    onlySuperAdmins(a.id(), b.id());
    long op = roleId("op");
    try (Connection gate = dataSource.getConnection()) {
      gate.setAutoCommit(false);
      try (PreparedStatement ps = gate.prepareStatement("SELECT id FROM role WHERE code = 'sa' FOR UPDATE")) {
        ps.executeQuery().close();
      }
      CountDownLatch start = new CountDownLatch(1);
      Future<?> f1 = pool.submit(() -> {
        start.await();
        staffService.changeRole(saCtx(a), b.id(), op, "互相改角色", true);
        return null;
      });
      Future<?> f2 = pool.submit(() -> {
        start.await();
        staffService.changeRole(saCtx(b), a.id(), op, "互相改角色", true);
        return null;
      });
      start.countDown();
      awaitQueued(2, "两个改角色都在等锁");
      assertThat(f1.isDone() || f2.isDone()).as("闸门没放开时两个事务都应该在排队等锁").isFalse();
      gate.commit();
      List<String> r = List.of(outcome(f1), outcome(f2));
      assertThat(activeSuperAdmins()).as("至少一个在职超管（结果 %s）", r).isEqualTo(1);
      assertThat(r).as("不死锁：一个成功、一个是最后一个超管").containsExactlyInAnyOrder("OK", "LAST_SUPER_ADMIN");
    }
  }

  @Test
  @DisplayName("🟡2 \"停用角色\"和\"新建员工选这个角色\"同时进行：不会出现\"员工已邀请、角色已停用\"；要么停用成功、新建被拒 ROLE_INVALID，要么新建成功、停用被拒 ROLE_IN_USE")
  void 停用角色和新建员工同时进行() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Cookie saC = login(sa1, OFFICE_IP);
    long helper = body(postJson("/api/admin/roles", OFFICE_IP, req("name", "并发" + System.nanoTime() % 1_000_000, "dataScope", "ALL", "perms", List.of("ZJ-01")),
        saC).andExpect(status().isOk())).get("id").asLong();
    int v = jdbc.queryForObject("SELECT version FROM role WHERE id = ?", Integer.class, helper);
    String email = "race" + System.nanoTime() + "@example.test";
    // 闸门锁这个角色；先让"停用"排上队，再发"新建"（少了锁时新建不排队，停用先数到 0 人，新建再插进去）
    List<Res> r = race("SELECT id FROM role WHERE id = ? FOR UPDATE", helper,
        () -> postJson("/api/admin/roles/" + helper + "/disable", OFFICE_IP, req("version", v), saC).andReturn(),
        () -> postJson("/api/admin/staff", OFFICE_IP, req("email", email, "name", "Race", "roleId", helper), saC).andReturn());
    String roleStatus = jdbc.queryForObject("SELECT status FROM role WHERE id = ?", String.class, helper);
    long users = count("SELECT COUNT(*) FROM staff WHERE role_id = ? AND status IN ('INVITED', 'ACTIVE')", helper);
    assertThat(roleStatus.equals("DISABLED") && users > 0).as("员工已邀请、角色却已停用（结果 %s）", r).isFalse();
    assertThat(r).noneMatch(x -> x.status() >= 500);
    if (roleStatus.equals("DISABLED")) {
      assertThat(r).containsExactly(new Res(200, "OK"), new Res(400, "ROLE_INVALID"));
      assertThat(count("SELECT COUNT(*) FROM staff WHERE email_lc = ?", email)).isZero();
    } else {
      assertThat(r).containsExactly(new Res(409, "ROLE_IN_USE"), new Res(200, "OK"));
      assertThat(users).isOne();
    }
  }

  @Test
  @DisplayName("🟢2 AC-14-60 真并发：SA1、SA2 拿同一个版本号同时保存\"财务助理\"：一个成功、一个 409 角色已被别人改过；版本只加 1，权限点是成功那个的，只有一条审计")
  void AC_14_60_同时保存同一个角色() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Staff sa2 = staff("sa", "SA2");
    Cookie c1 = login(sa1, OFFICE_IP);
    Cookie c2 = login(sa2, OFFICE_IP);
    String name = "财务助理" + System.nanoTime() % 1_000_000;
    long helper = body(postJson("/api/admin/roles", OFFICE_IP, req("name", name, "dataScope", "ALL", "perms", List.of("ZJ-01")), c1).andExpect(status().isOk()))
        .get("id").asLong();
    int v = jdbc.queryForObject("SELECT version FROM role WHERE id = ?", Integer.class, helper);
    long audits = count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'role' AND object_id = ?", String.valueOf(helper));
    List<Res> r = race("SELECT id FROM role WHERE id = ? FOR UPDATE", helper,
        () -> postJson("/api/admin/roles/" + helper, OFFICE_IP, req("name", name, "dataScope", "ALL", "perms", List.of("ZJ-01", "ZJ-02"), "version", v), c1).andReturn(),
        () -> postJson("/api/admin/roles/" + helper, OFFICE_IP, req("name", name, "dataScope", "ALL", "perms", List.of("ZJ-01", "KH-01"), "version", v), c2).andReturn());
    assertThat(r).containsExactlyInAnyOrder(new Res(200, "OK"), new Res(409, "ROLE_CHANGED"));
    List<String> perms = jdbc.queryForList("SELECT perm_code FROM role_permission WHERE role_id = ? ORDER BY perm_code", String.class, helper);
    assertThat(perms).isEqualTo(r.get(0).status() == 200 ? List.of("ZJ-01", "ZJ-02") : List.of("KH-01", "ZJ-01"));
    assertThat(jdbc.queryForObject("SELECT version FROM role WHERE id = ?", Integer.class, helper)).isEqualTo(v + 1);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'role' AND object_id = ?", String.valueOf(helper))).isEqualTo(audits + 1);
  }

  // ---------------------------------------------------------------- 全局锁顺序：在职超管集合 → 角色行（按角色号）→ 员工行（PR #12 运维安全审查 🟡2）

  long newRole(Cookie by, String... perms) throws Exception {
    return body(postJson("/api/admin/roles", OFFICE_IP, req("name", "锁序" + System.nanoTime() % 1_000_000, "dataScope", "ALL", "perms", List.of(perms)), by)
        .andExpect(status().isOk())).get("id").asLong();
  }

  Staff staffIn(long roleId, String name) {
    Staff s = staff("fn", name);
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", roleId, s.id());
    return s;
  }

  long roleOf(long staffId) {
    return jdbc.queryForObject("SELECT role_id FROM staff WHERE id = ?", Long.class, staffId);
  }

  int roleVersion(long roleId) {
    return jdbc.queryForObject("SELECT version FROM role WHERE id = ?", Integer.class, roleId);
  }

  @Test
  @DisplayName("🟡2(a) 把\"财务助理\"下的 T 改成别的角色，同时编辑\"财务助理\"的权限点：不死锁，两个都成功（以前改角色是\"员工 → 角色\"、编辑角色是\"角色 → 员工\"）")
  void 编辑角色和改它下面员工的角色同时进行() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Cookie saC = login(sa1, OFFICE_IP);
    long r = newRole(saC, "ZJ-01");
    long r2 = newRole(saC, "KH-01");
    Staff t = staffIn(r, "T");
    int v = roleVersion(r);
    String name = jdbc.queryForObject("SELECT name FROM role WHERE id = ?", String.class, r);
    // 闸门锁员工 T：先让"改 T 的角色"排上队，再发"编辑角色"（编辑角色要给 T 的权限版本 +1，也要等 T）
    List<Res> res = race("SELECT id FROM staff WHERE id = ? FOR UPDATE", t.id(),
        () -> postJson("/api/admin/staff/" + t.id() + "/role", OFFICE_IP, req("roleId", r2), saC).andReturn(),
        () -> postJson("/api/admin/roles/" + r, OFFICE_IP, req("name", name, "dataScope", "ALL", "perms", List.of("ZJ-01", "ZJ-02"), "version", v), saC).andReturn());
    assertThat(res).as("不死锁：两个都成功").containsExactly(new Res(200, "OK"), new Res(200, "OK"));
    assertThat(roleOf(t.id())).isEqualTo(r2);
    assertThat(roleVersion(r)).isEqualTo(v + 1);
    assertThat(jdbc.queryForList("SELECT perm_code FROM role_permission WHERE role_id = ? ORDER BY perm_code", String.class, r)).containsExactly("ZJ-01", "ZJ-02");
  }

  @Test
  @DisplayName("🟡2(b) 两个人同时互换角色（T1 从 R1 改到 R2、T2 从 R2 改到 R1）：不死锁，两个都成功")
  void 两个人同时互换角色() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Cookie saC = login(sa1, OFFICE_IP);
    long r1 = newRole(saC, "ZJ-01");
    long r2 = newRole(saC, "KH-01");
    Staff t1 = staffIn(r1, "T1");
    Staff t2 = staffIn(r2, "T2");
    // 闸门锁两个角色：两个请求都拿到自己的员工行后卡在角色上，放开后以前是各拿一个角色再等另一个
    List<Res> res = race("SELECT id FROM role WHERE id IN (?, ?) FOR UPDATE", List.of(r1, r2),
        () -> postJson("/api/admin/staff/" + t1.id() + "/role", OFFICE_IP, req("roleId", r2), saC).andReturn(),
        () -> postJson("/api/admin/staff/" + t2.id() + "/role", OFFICE_IP, req("roleId", r1), saC).andReturn());
    assertThat(res).as("不死锁：两个都成功").containsExactly(new Res(200, "OK"), new Res(200, "OK"));
    assertThat(roleOf(t1.id())).isEqualTo(r2);
    assertThat(roleOf(t2.id())).isEqualTo(r1);
  }

  @Test
  @DisplayName("🟡2 登录时锁员工只锁员工行（FOR UPDATE OF s）：编辑角色 R 的同时 R 下的员工输密码登录，不死锁，两个都成功")
  void 编辑角色和它下面的员工登录同时进行() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Cookie saC = login(sa1, OFFICE_IP);
    long r = newRole(saC, "ZJ-01");
    Staff t = staffIn(r, "T");
    int v = roleVersion(r);
    String name = jdbc.queryForObject("SELECT name FROM role WHERE id = ?", String.class, r);
    // 闸门锁角色 R：编辑角色先排上队；登录锁 T 时以前顺带要锁 R，拿着 T 等 R，编辑拿到 R 后又要等 T
    List<Res> res = race("SELECT id FROM role WHERE id = ? FOR UPDATE", r,
        () -> postJson("/api/admin/roles/" + r, OFFICE_IP, req("name", name, "dataScope", "ALL", "perms", List.of("ZJ-01", "ZJ-02"), "version", v), saC).andReturn(),
        () -> postJson("/api/admin/auth/login", OFFICE_IP, Map.of("email", t.email(), "password", PASSWORD)).andReturn());
    assertThat(res).as("不死锁：两个都成功").containsExactly(new Res(200, "OK"), new Res(200, "OK"));
    assertThat(roleVersion(r)).isEqualTo(v + 1);
  }

  // ---------------------------------------------------------------- 两处"先锁在职超管集合"（PR #13 测试审查 🟡3）

  /** 超管 by 邀请一个新超管，走到"设好密码、还没绑 2FA"：返回 [员工号, 令牌, 2FA 密钥]（激活要再调 invite/confirm） */
  Object[] pendingSuperAdmin(Cookie by, String name) throws Exception {
    return pending(by, name, "sa");
  }

  /** 已邀请、设好密码的员工：{员工号, 邀请令牌, 待绑定的 2FA 密钥} */
  Object[] pending(Cookie by, String name, String roleCode) throws Exception {
    String email = name.toLowerCase() + System.nanoTime() + "@example.test";
    long id = body(postJson("/api/admin/staff", OFFICE_IP, req("email", email, "name", name, "roleId", roleId(roleCode)), by).andExpect(status().isOk())).get("id").asLong();
    java.util.regex.Matcher m = java.util.regex.Pattern.compile("/invite#([A-Za-z0-9_-]{43})").matcher(decoded(mailsTo(email).getLast()));
    assertThat(m.find()).isTrue();
    String token = m.group(1);
    JsonNode sec = body(postJson("/api/admin/auth/invite/password", OFFICE_IP, Map.of("token", token, "password", PASSWORD)).andExpect(status().isOk()));
    return new Object[] {id, token, Reset2faTest.base32(sec.get("manualKey").asString())};
  }

  String statusOf(long id) {
    return jdbc.queryForObject("SELECT status FROM staff WHERE id = ?", String.class, id);
  }

  @Test
  @DisplayName("🟡3 接受超管邀请和禁用在职超管同时进行（A、B 在职，C 是已邀请的超管；C 激活的同时 B 禁用 A）：不死锁，两个都成功，剩 B、C 两个在职超管")
  void 接受超管邀请和禁用在职超管同时进行() throws Exception {
    Staff a = staff("sa", "SA-A");
    Staff b = staff("sa", "SA-B");
    Cookie cb = login(b, OFFICE_IP);
    Object[] c = pendingSuperAdmin(cb, "SAC");
    long cId = (long) c[0];
    onlySuperAdmins(a.id(), b.id());
    // 闸门锁 C 这一行：激活 C 先排上队，B 禁用 A 时锁在职超管集合（role_id 索引上"超管"那一段，C 也在里面）排在后面
    List<Res> r = race("SELECT id FROM staff WHERE id = ? FOR UPDATE", List.of(cId),
        () -> postJson("/api/admin/auth/invite/confirm", OFFICE_IP, Map.of("token", c[1], "code", code((byte[]) c[2]))).andReturn(),
        () -> postJson("/api/admin/staff/" + a.id() + "/disable", OFFICE_IP, req(), cb).andReturn());
    assertThat(r).as("不死锁：两个都成功").containsExactly(new Res(200, "OK"), new Res(200, "OK"));
    assertThat(statusOf(cId)).isEqualTo("ACTIVE");
    assertThat(statusOf(a.id())).isEqualTo("DISABLED");
    assertThat(activeSuperAdmins()).isEqualTo(2);
  }

  @Test
  @DisplayName("🟡3 没有在职超管时两个已邀请的超管同时激活（首位超管）：先锁在职超管集合，两人串行——先激活的成功、另一个被作废（409 INVITE_USED，邀请已作废）；不死锁（去掉预锁会互等对方的行、死锁回 STATE_CHANGED）")
  void 两个已邀请的超管同时激活() throws Exception {
    Staff a = staff("sa", "SA-A");
    Cookie ca = login(a, OFFICE_IP);
    Object[] c1 = pendingSuperAdmin(ca, "SAC1");
    Object[] c2 = pendingSuperAdmin(ca, "SAC2");
    long id1 = (long) c1[0];
    long id2 = (long) c2[0];
    // 在职超管全停掉（A 也停，用完恢复）：C1、C2 谁先激活谁就是"首位超管"，要把另一个作废
    onlySuperAdmins(a.id(), a.id());
    jdbc.update("UPDATE staff SET status = 'DISABLED' WHERE id = ?", a.id());
    disabledOthers.add(a.id());
    assertThat(activeSuperAdmins()).isZero();
    long audits = count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'staff' AND object_id IN (?, ?)", String.valueOf(id1), String.valueOf(id2));
    List<Res> r = race("SELECT id FROM staff WHERE id IN (?, ?) FOR UPDATE", List.of(id1, id2),
        () -> postJson("/api/admin/auth/invite/confirm", OFFICE_IP, Map.of("token", c1[1], "code", code((byte[]) c1[2]))).andReturn(),
        () -> postJson("/api/admin/auth/invite/confirm", OFFICE_IP, Map.of("token", c2[1], "code", code((byte[]) c2[2]))).andReturn());
    assertThat(r).as("串行：一个激活、另一个已被作废（结果 %s）", r).containsExactlyInAnyOrder(new Res(200, "OK"), new Res(409, "INVITE_USED"));
    assertThat(List.of(statusOf(id1), statusOf(id2))).containsExactlyInAnyOrder("ACTIVE", "VOIDED");
    assertThat(activeSuperAdmins()).isOne();
    // 审计：一条"接受邀请"、一条"首位超管·作废其余邀请"
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'staff' AND object_id IN (?, ?)", String.valueOf(id1), String.valueOf(id2)))
        .isEqualTo(audits + 2);
  }

  @Test
  @DisplayName("🟡3 新建超管员工和超管禁用另一个超管同时进行：新建超管先锁在职超管集合再锁\"超管\"角色，不死锁，两个都成功（去掉预锁：新建拿着角色行等插进\"超管\"那一段，禁用拿着那一段等角色行，死锁）")
  void 新建超管和禁用超管同时进行() throws Exception {
    Staff a = staff("sa", "SA-A");
    Staff b = staff("sa", "SA-B");
    Staff d = staff("sa", "SA-D");
    Cookie ca = login(a, OFFICE_IP);
    onlySuperAdmins(a.id(), b.id());
    jdbc.update("UPDATE staff SET status = 'ACTIVE' WHERE id = ?", d.id());
    String email = "newsa" + System.nanoTime() + "@example.test";
    long fn = roleId("fn");
    // 闸门：另一条连接先插一行同邮箱的员工（不提交）占住邮箱唯一键：新建员工锁完角色、插员工时卡在这里（还没插进 role_id 索引）；
    // 禁用排在后面。闸门回滚后新建接着插进"超管"那一段索引
    List<Res> r = race(conn -> {
      try (PreparedStatement ps = conn.prepareStatement("INSERT INTO staff (email, email_lc, name, role_id, status, created_at) VALUES (?, ?, 'gate', ?, 'INVITED', NOW())")) {
        ps.setString(1, email);
        ps.setString(2, email);
        ps.setLong(3, fn);
        ps.executeUpdate();
      }
    },
        () -> postJson("/api/admin/staff", OFFICE_IP, req("email", email, "name", "NewSA", "roleId", roleId("sa")), ca).andReturn(),
        () -> postJson("/api/admin/staff/" + b.id() + "/disable", OFFICE_IP, req(), ca).andReturn());
    assertThat(r).as("不死锁：两个都成功").containsExactly(new Res(200, "OK"), new Res(200, "OK"));
    assertThat(jdbc.queryForObject("SELECT r.code FROM staff s JOIN role r ON r.id = s.role_id WHERE s.email_lc = ?", String.class, email)).isEqualTo("sa");
    assertThat(statusOf(b.id())).isEqualTo("DISABLED");
    assertThat(activeSuperAdmins()).isEqualTo(2);
  }

  @Test
  @DisplayName("PR #13 运维安全审查 🟢1：接受邀请时先不加锁看一眼（不是超管），锁住之前他被改成了超管 → 没拿超管集合的锁，409 STATE_CHANGED，没激活、邀请没用掉、没审计；以前会照样激活（不按全局锁顺序）")
  void 接受邀请看一眼后被改成超管() throws Exception {
    Staff a = staff("sa", "SA-A");
    Cookie ca = login(a, OFFICE_IP);
    Object[] c = pending(ca, "FNX", "fn");
    long cId = (long) c[0];
    long audits = count("SELECT COUNT(*) FROM audit_log");
    long sas = activeSuperAdmins();
    MvcResult r;
    try (Connection gate = dataSource.getConnection()) {
      gate.setAutoCommit(false);
      try (PreparedStatement ps = gate.prepareStatement("SELECT id FROM staff WHERE id = ? FOR UPDATE")) {
        ps.setLong(1, cId);
        ps.execute();
      }
      Future<MvcResult> f = pool.submit(() -> postJson("/api/admin/auth/invite/confirm", OFFICE_IP, Map.of("token", c[1], "code", code((byte[]) c[2]))).andReturn());
      awaitQueued(1, "接受邀请看过一眼、在等他这一行的锁");
      try (PreparedStatement ps = gate.prepareStatement("UPDATE staff SET role_id = ? WHERE id = ?")) {
        ps.setLong(1, roleId("sa"));
        ps.setLong(2, cId);
        ps.execute();
      }
      gate.commit();
      r = f.get(30, TimeUnit.SECONDS);
    }
    assertThat(res(r)).isEqualTo(new Res(409, "STATE_CHANGED"));
    assertThat(statusOf(cId)).isEqualTo("INVITED");
    assertThat(count("SELECT COUNT(*) FROM staff_invite WHERE staff_id = ? AND used_at IS NOT NULL", cId)).isZero();
    assertThat(activeSuperAdmins()).isEqualTo(sas);
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits);
    jdbc.update("UPDATE staff SET status = 'VOIDED' WHERE id = ?", cId);
  }

  @Test
  @DisplayName("PR #13 运维安全审查 🟢1：过期的超管邀请链接先报 410，不去锁在职超管集合（未登录接口不该能让超管集合排队）：别人锁着超管集合时也马上回")
  void 过期的超管邀请不等超管集合的锁() throws Exception {
    Staff a = staff("sa", "SA-A");
    Cookie ca = login(a, OFFICE_IP);
    Object[] c = pendingSuperAdmin(ca, "SAX");
    long cId = (long) c[0];
    jdbc.update("UPDATE staff_invite SET expires_at = '2000-01-01 00:00:00' WHERE staff_id = ?", cId);
    long audits = count("SELECT COUNT(*) FROM audit_log");
    try (Connection gate = dataSource.getConnection()) {
      gate.setAutoCommit(false);
      try (PreparedStatement ps = gate.prepareStatement("SELECT s.id FROM staff s WHERE s.role_id = ? FOR UPDATE OF s")) {
        ps.setLong(1, roleId("sa"));
        ps.execute();
      }
      Future<MvcResult> f = pool.submit(() -> postJson("/api/admin/auth/invite/confirm", OFFICE_IP, Map.of("token", c[1], "code", code((byte[]) c[2]))).andReturn());
      MvcResult r;
      try {
        r = f.get(5, TimeUnit.SECONDS);
      } catch (java.util.concurrent.TimeoutException e) {
        throw new AssertionError("过期的链接在等超管集合的锁（5 秒没回）");
      } finally {
        gate.rollback();
      }
      assertThat(res(r)).isEqualTo(new Res(410, "INVITE_EXPIRED"));
    }
    assertThat(statusOf(cId)).isEqualTo("INVITED");
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits);
    jdbc.update("UPDATE staff SET status = 'VOIDED' WHERE id = ?", cId);
  }

  // ---------------------------------------------------------------- PR #14 测试审查 🟡1：角色刚加上 ★ 和把它分给员工同时进行

  long newRole(Cookie by, String perm) throws Exception {
    return body(postJson("/api/admin/roles", OFFICE_IP, req("name", "并发角色" + System.nanoTime() % 1_000_000, "dataScope", "ALL", "perms", List.of(perm)), by)
        .andExpect(status().isOk())).get("id").asLong();
  }

  /** 有 XT-01、不是超管的"人事"（他自己的角色只有 XT-01） */
  Staff hr(Cookie saC) throws Exception {
    long r = newRole(saC, "XT-01");
    Staff h = staff("op", "HR");
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", r, h.id());
    return h;
  }

  /**
   * 闸门模拟"超管正在给角色加 ★、还没提交"：锁住角色行、插 ZJ-04，等 call 排上队（在等这一行）再提交。
   * call 等到锁时必须看到刚提交的 ★：判 ★ 要加锁读（rolePermsForShare）；换成普通读会读到等锁前就定下的快照（还没 ★）而放行。
   */
  Res starGate(long roleId, Callable<MvcResult> call) throws Exception {
    try (Connection gate = dataSource.getConnection()) {
      gate.setAutoCommit(false);
      try (PreparedStatement ps = gate.prepareStatement("SELECT id FROM role WHERE id = ? FOR UPDATE")) {
        ps.setLong(1, roleId);
        ps.execute();
      }
      try (PreparedStatement ps = gate.prepareStatement("INSERT INTO role_permission (role_id, perm_code) VALUES (?, 'ZJ-04')")) {
        ps.setLong(1, roleId);
        ps.execute();
      }
      Future<MvcResult> f = pool.submit(call);
      awaitQueued(1, "请求在等角色行的锁");
      assertThat(f.isDone()).as("闸门没提交时请求应该在排队").isFalse();
      gate.commit();
      return res(f.get(30, TimeUnit.SECONDS));
    }
  }

  @Test
  @DisplayName("PR #14 测试审查 🟡1：人事新建员工选角色 P 的同时，超管给 P 加上 ★（还没提交）：新建等锁、看到 ★ → 403 HIGH_RISK_ROLE，没建人、没发信、没审计")
  void 新建员工时角色刚加上星() throws Exception {
    Cookie saC = login(staff("sa", "SA1"), OFFICE_IP);
    long p = newRole(saC, "KH-01");
    Cookie hC = login(hr(saC), OFFICE_IP);
    String email = "stargate" + System.nanoTime() + "@example.test";
    long staffN = count("SELECT COUNT(*) FROM staff");
    long audits = count("SELECT COUNT(*) FROM audit_log");
    long mails = count("SELECT COUNT(*) FROM mail_outbox");
    Res r = starGate(p, () -> postJson("/api/admin/staff", OFFICE_IP, req("email", email, "name", "Star", "roleId", p), hC).andReturn());
    assertThat(r).isEqualTo(new Res(403, "HIGH_RISK_ROLE"));
    assertThat(count("SELECT COUNT(*) FROM staff")).isEqualTo(staffN);
    assertThat(count("SELECT COUNT(*) FROM staff WHERE email_lc = ?", email)).isZero();
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits);
    assertThat(count("SELECT COUNT(*) FROM mail_outbox")).isEqualTo(mails);
  }

  @Test
  @DisplayName("PR #14 测试审查 🟡1：人事把 T 改成角色 P 的同时，超管给 P 加上 ★（还没提交）：改角色等锁、看到 ★ → 403 HIGH_RISK_ROLE，T 的角色、权限版本、会话、审计、发信都没变")
  void 改角色时角色刚加上星() throws Exception {
    Cookie saC = login(staff("sa", "SA1"), OFFICE_IP);
    long from = newRole(saC, "KH-01");
    long p = newRole(saC, "KH-01");
    Cookie hC = login(hr(saC), OFFICE_IP);
    Staff t = staff("op", "T");
    login(t, OFFICE_IP);
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", from, t.id());
    int pv = jdbc.queryForObject("SELECT perm_version FROM staff WHERE id = ?", Integer.class, t.id());
    long sessions = liveSessions(t.id());
    long audits = count("SELECT COUNT(*) FROM audit_log");
    long mails = count("SELECT COUNT(*) FROM mail_outbox");
    Res r = starGate(p, () -> postJson("/api/admin/staff/" + t.id() + "/role", OFFICE_IP, req("roleId", p), hC).andReturn());
    assertThat(r).isEqualTo(new Res(403, "HIGH_RISK_ROLE"));
    assertThat(jdbc.queryForObject("SELECT role_id FROM staff WHERE id = ?", Long.class, t.id())).isEqualTo(from);
    assertThat(jdbc.queryForObject("SELECT perm_version FROM staff WHERE id = ?", Integer.class, t.id())).isEqualTo(pv);
    assertThat(liveSessions(t.id())).isEqualTo(sessions);
    assertThat(statusOf(t.id())).isEqualTo("ACTIVE");
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits);
    assertThat(count("SELECT COUNT(*) FROM mail_outbox")).isEqualTo(mails);
  }

  @Test
  @DisplayName("PR #14 测试审查 🟡1：人事恢复角色 P 下已禁用的 D 的同时，超管给 P 加上 ★（还没提交）：恢复等锁、看到 ★ → 403 HIGH_RISK_ROLE，D 还是已禁用、角色没变、没审计、没发信")
  void 恢复时角色刚加上星() throws Exception {
    Cookie saC = login(staff("sa", "SA1"), OFFICE_IP);
    long p = newRole(saC, "KH-01");
    Cookie hC = login(hr(saC), OFFICE_IP);
    Staff d = staff("op", "D", "DISABLED");
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", p, d.id());
    jdbc.update("INSERT INTO staff_invite (token_hash, staff_id, created_at, expires_at, used_at) VALUES (?, ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))",
        Tokens.sha256(Tokens.newToken()), d.id());
    long audits = count("SELECT COUNT(*) FROM audit_log");
    long mails = count("SELECT COUNT(*) FROM mail_outbox");
    Res r = starGate(p, () -> postJson("/api/admin/staff/" + d.id() + "/restore", OFFICE_IP, req(), hC).andReturn());
    assertThat(r).isEqualTo(new Res(403, "HIGH_RISK_ROLE"));
    assertThat(statusOf(d.id())).isEqualTo("DISABLED");
    assertThat(jdbc.queryForObject("SELECT role_id FROM staff WHERE id = ?", Long.class, d.id())).isEqualTo(p);
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits);
    assertThat(count("SELECT COUNT(*) FROM mail_outbox")).isEqualTo(mails);
  }

  // ---------------------------------------------------------------- PR #14 测试审查 🟡2：两个超管同时用同一个作废邮箱新建

  @Test
  @DisplayName("PR #14 测试审查 🟡2：两个超管同时用同一个\"邀请已作废\"的邮箱新建员工（一个大写、分到不同角色）：一个成功、一个 409 EMAIL_EXISTS；占着这个邮箱的只有新建的那 1 行，旧行是 voided:号，审计和邀请信各只多 1")
  void 两个超管同时用作废邮箱新建() throws Exception {
    Cookie c1 = login(staff("sa", "SA1"), OFFICE_IP);
    Cookie c2 = login(staff("sa", "SA2"), OFFICE_IP);
    Staff old = staff("op", "VOID", "VOIDED");
    String lc = old.email();
    long audits = count("SELECT COUNT(*) FROM audit_log WHERE action = '新建员工'");
    long mails = count("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'STAFF_INVITE'");
    // 闸门锁住旧行：两个请求都在腾邮箱（条件更新旧行）那一步排队；角色不同，角色行的锁不让它们提前排队
    List<Res> r = race("SELECT id FROM staff WHERE id = ? FOR UPDATE", old.id(),
        () -> postJson("/api/admin/staff", OFFICE_IP, req("email", lc, "name", "R1", "roleId", roleId("op")), c1).andReturn(),
        () -> postJson("/api/admin/staff", OFFICE_IP, req("email", lc.toUpperCase(), "name", "R2", "roleId", roleId("fn")), c2).andReturn());
    assertThat(r).containsExactly(new Res(200, "OK"), new Res(409, "EMAIL_EXISTS"));
    assertThat(count("SELECT COUNT(*) FROM staff WHERE email_lc = ?", lc)).isOne();
    assertThat(jdbc.queryForObject("SELECT name FROM staff WHERE email_lc = ?", String.class, lc)).isEqualTo("R1");
    assertThat(count("SELECT COUNT(*) FROM staff WHERE LOWER(email) = ?", lc)).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT email_lc FROM staff WHERE id = ?", String.class, old.id())).isEqualTo("voided:" + old.id());
    assertThat(statusOf(old.id())).isEqualTo("VOIDED");
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '新建员工'")).isEqualTo(audits + 1);
    assertThat(count("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'STAFF_INVITE'")).isEqualTo(mails + 1);
  }

  // ---------------------------------------------------------------- PR #14 测试审查 🟢1：admin-init 撞唯一索引

  @Test
  @DisplayName("PR #14 测试审查 🟢1：admin-init 建首位超管时，另一个事务刚用同一个邮箱插了员工（还没提交）：admin-init 插入等锁、对方提交后撞唯一索引 → 409 EMAIL_EXISTS（以前冒 500），没建人、旧链接没作废、没审计")
  void 首位超管撞上同时新建的同一邮箱() throws Exception {
    List<Long> others = jdbc.queryForList("SELECT s.id FROM staff s JOIN role r ON r.id = s.role_id WHERE r.code = 'sa' AND s.status = 'ACTIVE'", Long.class);
    for (long o : others) jdbc.update("UPDATE staff SET status = 'DISABLED' WHERE id = ?", o);
    disabledOthers.addAll(others);
    String email = "bootrace" + System.nanoTime() + "@example.test";
    long staffN = count("SELECT COUNT(*) FROM staff");
    long audits = count("SELECT COUNT(*) FROM audit_log");
    long revoked = count("SELECT COUNT(*) FROM staff_invite WHERE revoked_at IS NOT NULL");
    long mails = count("SELECT COUNT(*) FROM mail_outbox");
    Object out;
    try (Connection gate = dataSource.getConnection()) {
      gate.setAutoCommit(false);
      try (PreparedStatement ps = gate.prepareStatement("INSERT INTO staff (email, email_lc, name, role_id, status, created_at) VALUES (?, ?, 'gate', ?, 'INVITED', UTC_TIMESTAMP(3))")) {
        ps.setString(1, email);
        ps.setString(2, email);
        ps.setLong(3, roleId("op"));
        ps.execute();
      }
      Future<Object> f = pool.submit(() -> {
        try {
          return staffService.bootstrap(email, "新超管", "测试", Map.of());
        } catch (BizException e) {
          return e;
        }
      });
      awaitQueued(1, "admin-init 在等同一邮箱那一行");
      assertThat(f.isDone()).isFalse();
      gate.commit();
      out = f.get(30, TimeUnit.SECONDS);
    }
    assertThat(out).isInstanceOf(BizException.class);
    assertThat(((BizException) out).status()).isEqualTo(409);
    assertThat(((BizException) out).code()).isEqualTo("EMAIL_EXISTS");
    assertThat(count("SELECT COUNT(*) FROM staff")).isEqualTo(staffN + 1);
    assertThat(jdbc.queryForObject("SELECT name FROM staff WHERE email_lc = ?", String.class, email)).isEqualTo("gate");
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits);
    assertThat(count("SELECT COUNT(*) FROM staff_invite WHERE revoked_at IS NOT NULL")).isEqualTo(revoked);
    assertThat(count("SELECT COUNT(*) FROM mail_outbox")).isEqualTo(mails);
    jdbc.update("UPDATE staff SET status = 'VOIDED' WHERE email_lc = ?", email);
  }
}
