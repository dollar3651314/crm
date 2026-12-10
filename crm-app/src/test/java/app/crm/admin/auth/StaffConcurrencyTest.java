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
 * 数据库账号没有 PROCESS 权限看不到锁等待，"都排上队"靠等一会儿（{@link #QUEUE_MS}）；机器再慢也只会让变异体偶尔漏抓，不会让正确的代码失败。
 */
class StaffConcurrencyTest extends AdminTestSupport {
  static final long QUEUE_MS = 1500;

  @Autowired
  DataSource dataSource;
  @Autowired
  StaffService staffService;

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
    try (Connection gate = dataSource.getConnection()) {
      gate.setAutoCommit(false);
      try (PreparedStatement ps = gate.prepareStatement(gateSql)) {
        for (int i = 0; i < gateArgs.size(); i++) ps.setObject(i + 1, gateArgs.get(i));
        ps.executeQuery().close();
      }
      CountDownLatch start = new CountDownLatch(1);
      Future<MvcResult> f1 = pool.submit(() -> {
        start.await();
        return first.call();
      });
      start.countDown();
      Thread.sleep(QUEUE_MS);
      Future<MvcResult> f2 = pool.submit(second);
      Thread.sleep(QUEUE_MS);
      assertThat(f1.isDone()).as("闸门没放开时第一个请求应该在排队等锁").isFalse();
      gate.commit();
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
      Thread.sleep(QUEUE_MS);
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
}
