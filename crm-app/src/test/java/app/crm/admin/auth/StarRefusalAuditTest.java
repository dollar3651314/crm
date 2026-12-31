package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import javax.lang.model.element.Modifier;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import tools.jackson.databind.JsonNode;

/**
 * 绕过页面的 ★ 请求被拒 → "越权·★"审计（Amos 2026-12-11，{@link StarRefusalAudit}）：记谁、哪个接口、哪些 ★ 权限点、结果；不发信；
 * 同一个人、接口、结果一分钟最多一条（多出来的计数写进下一条，或由定时任务 / 停机时补记）；被拒这条路上别的都不变（响应、业务数据、会话、发信、别的审计）。
 * 另有机器检查：生产代码里每个 403 错误码都要归类（算 ★ / 不算 ★），新加的不归类就红。
 */
class StarRefusalAuditTest extends AdminTestSupport {
  static final String STAR_ROWS = "SELECT COUNT(*) FROM audit_log WHERE action = '" + StarRefusalAudit.ACTION + "' AND actor_type = 'STAFF' AND actor_id = ?";

  long count(String sql, Object... args) {
    return jdbc.queryForObject(sql, Long.class, args);
  }

  String uniq(String p) {
    return p + (System.nanoTime() % 1_000_000);
  }

  Map<String, Object> req(Object... kv) {
    Map<String, Object> m = new java.util.LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
    m.putIfAbsent("reason", "按需调整");
    m.putIfAbsent("confirm", true);
    return m;
  }

  long createRole(Cookie by, String name, String scope, String... perms) throws Exception {
    return body(postJson("/api/admin/roles", OFFICE_IP, req("name", name, "dataScope", scope, "perms", List.of(perms)), by).andExpect(status().isOk()))
        .get("id").asLong();
  }

  /** 有 XT-01、不是超管的"人事" */
  Staff hr(Cookie saC, String name) throws Exception {
    long hr = createRole(saC, uniq("人事"), "ALL", "XT-01");
    Staff h = staff("op", name);
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", hr, h.id());
    return h;
  }

  List<Map<String, Object>> starRows(long staffId) {
    return jdbc.queryForList("SELECT actor_type, actor_name, category, object_type, object_id, ip, reason, high_risk, CAST(extra_json AS CHAR) AS extra"
        + " FROM audit_log WHERE action = ? AND actor_type = 'STAFF' AND actor_id = ? ORDER BY id", StarRefusalAudit.ACTION, staffId);
  }

  static JsonNode json(Object s) {
    return JSON.readTree(String.valueOf(s));
  }

  @Test
  @DisplayName("人事 H1 绕过页面新建员工到 ★ 角色、两次把人改成 ★ 角色：响应照旧 403 HIGH_RISK_ROLE；两个接口各记一条\"越权·★\"（谁、哪个接口、哪些 ★ 权限点、结果，高危），"
      + "同一接口一分钟内的第二次只计数；员工、角色、会话、发信、别的审计都没变；过了一分钟再被拒记下一条，写明上一条之后有 2 次没单独记、对象是谁")
  void 带星角色被拒记一条() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Cookie saC = login(sa1, OFFICE_IP);
    long star = createRole(saC, uniq("带星"), "ALL", "KH-01", "ZJ-04");
    long plain = createRole(saC, uniq("不带星"), "ALL", "KH-01");
    Staff h1 = hr(saC, "H1");
    Cookie hC = login(h1, OFFICE_IP);
    Staff t = staff("op", "T");
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", plain, t.id());
    long staffN = count("SELECT COUNT(*) FROM staff");
    long mails = count("SELECT COUNT(*) FROM mail_outbox");
    long others = count("SELECT COUNT(*) FROM audit_log WHERE action <> ?", StarRefusalAudit.ACTION);
    long pv = count("SELECT perm_version FROM staff WHERE id = ?", t.id());

    JsonNode r1 = body(postJson("/api/admin/staff", OFFICE_IP, req("email", "star" + System.nanoTime() + "@example.test", "name", "S", "roleId", star), hC)
        .andExpect(status().isForbidden()));
    assertThat(r1.get("code").asString()).isEqualTo("HIGH_RISK_ROLE");
    assertThat(r1.get("message").asString()).contains("只有超管能分给员工");
    assertThat(r1.get("perms").get(0).asString()).isEqualTo("ZJ-04");
    postJson("/api/admin/staff/" + t.id() + "/role", OFFICE_IP, req("roleId", star), hC).andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("HIGH_RISK_ROLE"));
    postJson("/api/admin/staff/" + t.id() + "/role", OFFICE_IP, req("roleId", star), hC).andExpect(status().isForbidden());

    List<Map<String, Object>> rows = starRows(h1.id());
    assertThat(rows).hasSize(2);
    Map<String, Object> row = rows.get(0);
    assertThat(row).containsEntry("actor_type", "STAFF").containsEntry("actor_name", "H1").containsEntry("category", AdminAuthService.CATEGORY)
        .containsEntry("ip", OFFICE_IP).containsEntry("reason", null).containsEntry("high_risk", true).containsEntry("object_id", null);
    JsonNode x = json(row.get("extra"));
    assertThat(x.get("api").asString()).isEqualTo("POST /api/admin/staff");
    assertThat(x.get("perms").get(0).asString()).isEqualTo("ZJ-04");
    assertThat(x.get("result").asString()).isEqualTo("HIGH_RISK_ROLE");
    assertThat(x.has("notRecordedBefore")).isFalse();
    assertThat(rows.get(1)).containsEntry("object_type", "staff").containsEntry("object_id", String.valueOf(t.id()));
    assertThat(json(rows.get(1).get("extra")).get("api").asString()).isEqualTo("POST /api/admin/staff/{id}/role");
    // 被拒这条路上别的都没变
    assertThat(count("SELECT COUNT(*) FROM staff")).isEqualTo(staffN);
    assertThat(count("SELECT role_id FROM staff WHERE id = ?", t.id())).isEqualTo(plain);
    assertThat(count("SELECT perm_version FROM staff WHERE id = ?", t.id())).isEqualTo(pv);
    assertThat(count("SELECT COUNT(*) FROM mail_outbox")).isEqualTo(mails);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action <> ?", StarRefusalAudit.ACTION)).isEqualTo(others);

    // 59 秒：还在一分钟里，不记
    clock.advance(Duration.ofSeconds(59));
    postJson("/api/admin/staff/" + t.id() + "/role", OFFICE_IP, req("roleId", star), hC).andExpect(status().isForbidden());
    assertThat(count(STAR_ROWS, h1.id())).isEqualTo(2);
    // 再过 2 秒（离这个接口的上一条 61 秒）：记下一条，上一条之后有 2 次没单独记，对象都是员工 T
    clock.advance(Duration.ofSeconds(2));
    postJson("/api/admin/staff/" + t.id() + "/role", OFFICE_IP, req("roleId", star), hC).andExpect(status().isForbidden());
    rows = starRows(h1.id());
    assertThat(rows).hasSize(3);
    assertThat(rows.get(2)).containsEntry("object_type", "staff").containsEntry("object_id", String.valueOf(t.id()));
    JsonNode x2 = json(rows.get(2).get("extra"));
    assertThat(x2.get("api").asString()).isEqualTo("POST /api/admin/staff/{id}/role");
    assertThat(x2.get("notRecordedBefore").asLong()).isEqualTo(2);
    assertThat(x2.get("notRecordedTargets").toString()).isEqualTo("[\"" + t.id() + "\"]");
    assertThat(count("SELECT COUNT(*) FROM mail_outbox")).isEqualTo(mails);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action <> ?", StarRefusalAudit.ACTION)).isEqualTo(others);
    assertThat(count("SELECT role_id FROM staff WHERE id = ?", t.id())).isEqualTo(plain);
  }

  @Autowired
  StarRefusalAudit starAudit;

  @Test
  @DisplayName("限额按\"人 + 接口 + 结果\"分开（PR #20 审查 🟡2）：同一个人一分钟里先被拒改角色、再禁用超管 SA3、再建带 ★ 的角色、再改 SA3 的角色（同接口不同结果），四条都记、各自的对象和结果都在；"
      + "同一接口又被拒的两次（SA3、SA4）只计数，窗口没过定时补记不写，过了一分钟定时补记一条（2 次、对象 SA3 和 SA4），只补一次；停机时还没写的也补记；不发信、别的审计不变")
  void 限额分开且计数不丢() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Staff sa3 = staff("sa", "SA3");
    Staff sa4 = staff("sa", "SA4");
    Cookie saC = login(sa1, OFFICE_IP);
    long star = createRole(saC, uniq("带星"), "ALL", "KH-01", "ZJ-04");
    Staff h1 = hr(saC, "H1");
    Cookie c1 = login(h1, OFFICE_IP);
    Staff t = staff("op", "T");
    long mails = count("SELECT COUNT(*) FROM mail_outbox");
    long others = count("SELECT COUNT(*) FROM audit_log WHERE action <> ?", StarRefusalAudit.ACTION);
    postJson("/api/admin/staff/" + t.id() + "/role", OFFICE_IP, req("roleId", star), c1).andExpect(status().isForbidden());
    postJson("/api/admin/staff/" + sa3.id() + "/disable", OFFICE_IP, req(), c1).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("SUPER_ADMIN_ONLY"));
    postJson("/api/admin/roles", OFFICE_IP, req("name", uniq("偷加"), "dataScope", "ALL", "perms", List.of("ZJ-04")), c1).andExpect(status().isForbidden());
    // 同一个接口、不同的结果（改超管的角色 → SUPER_ADMIN_ONLY）：也单独记
    postJson("/api/admin/staff/" + sa3.id() + "/role", OFFICE_IP, req("roleId", star), c1).andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("SUPER_ADMIN_ONLY"));
    List<Map<String, Object>> rows = starRows(h1.id());
    assertThat(rows).hasSize(4);
    assertThat(json(rows.get(3).get("extra")).get("api").asString()).isEqualTo("POST /api/admin/staff/{id}/role");
    assertThat(json(rows.get(3).get("extra")).get("result").asString()).isEqualTo("SUPER_ADMIN_ONLY");
    assertThat(rows.get(0)).containsEntry("object_id", String.valueOf(t.id()));
    assertThat(json(rows.get(0).get("extra")).get("result").asString()).isEqualTo("HIGH_RISK_ROLE");
    assertThat(rows.get(1)).containsEntry("object_type", "staff").containsEntry("object_id", String.valueOf(sa3.id()));
    assertThat(json(rows.get(1).get("extra")).get("result").asString()).isEqualTo("SUPER_ADMIN_ONLY");
    assertThat(json(rows.get(2).get("extra")).get("result").asString()).isEqualTo("HIGH_RISK_PERM");
    assertThat(json(rows.get(2).get("extra")).get("perms").get(0).asString()).isEqualTo("ZJ-04");

    // 同一接口一分钟内又被拒两次：只计数
    postJson("/api/admin/staff/" + sa3.id() + "/disable", OFFICE_IP, req(), c1).andExpect(status().isForbidden());
    postJson("/api/admin/staff/" + sa4.id() + "/disable", OFFICE_IP, req(), c1).andExpect(status().isForbidden());
    assertThat(count(STAR_ROWS, h1.id())).isEqualTo(4);
    clock.advance(Duration.ofSeconds(30));
    starAudit.flushExpired();
    assertThat(count(STAR_ROWS, h1.id())).as("窗口没过不补记").isEqualTo(4);
    clock.advance(Duration.ofSeconds(31));
    starAudit.flushExpired();
    rows = starRows(h1.id());
    assertThat(rows).hasSize(5);
    Map<String, Object> f = rows.get(4);
    assertThat(f).containsEntry("actor_name", "H1").containsEntry("ip", OFFICE_IP).containsEntry("high_risk", true).containsEntry("object_id", null);
    JsonNode fx = json(f.get("extra"));
    assertThat(fx.get("api").asString()).isEqualTo("POST /api/admin/staff/{id}/disable");
    assertThat(fx.get("result").asString()).isEqualTo("SUPER_ADMIN_ONLY");
    assertThat(fx.get("notRecordedBefore").asLong()).isEqualTo(2);
    assertThat(fx.get("notRecordedTargets").toString()).isEqualTo("[\"" + sa3.id() + "\",\"" + sa4.id() + "\"]");
    starAudit.flushExpired();
    assertThat(count(STAR_ROWS, h1.id())).as("只补一次").isEqualTo(5);
    // 补记后再被拒：新窗口，马上记，不带之前的计数
    postJson("/api/admin/staff/" + sa4.id() + "/disable", OFFICE_IP, req(), c1).andExpect(status().isForbidden());
    rows = starRows(h1.id());
    assertThat(rows).hasSize(6);
    assertThat(json(rows.get(5).get("extra")).has("notRecordedBefore")).isFalse();
    // 停机：窗口内还没写的次数也补记（Spring 关闭时调 destroy）
    postJson("/api/admin/staff/" + sa4.id() + "/disable", OFFICE_IP, req(), c1).andExpect(status().isForbidden());
    assertThat(count(STAR_ROWS, h1.id())).isEqualTo(6);
    starAudit.destroy();
    rows = starRows(h1.id());
    assertThat(rows).hasSize(7);
    assertThat(json(rows.get(6).get("extra")).get("notRecordedBefore").asLong()).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT status FROM staff WHERE id = ?", String.class, sa4.id())).isEqualTo("ACTIVE");
    assertThat(count("SELECT COUNT(*) FROM mail_outbox")).isEqualTo(mails);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action <> ?", StarRefusalAudit.ACTION)).isEqualTo(others);
  }

  @Test
  @DisplayName("定时补记真的挂在定时任务上（间隔读 crm.admin.star-audit-flush-ms），停机补记挂在 Spring 关闭回调上")
  void 补记挂上了() throws Exception {
    Scheduled sch = StarRefusalAudit.class.getDeclaredMethod("flushExpired").getAnnotation(Scheduled.class);
    assertThat(sch).isNotNull();
    assertThat(sch.fixedDelayString()).contains("crm.admin.star-audit-flush-ms");
    assertThat(DisposableBean.class).isAssignableFrom(StarRefusalAudit.class);
  }

  @Test
  @DisplayName("别的 ★ 被拒也记：★ 权限点加进角色（HIGH_RISK_PERM）、改 ★ 角色的数据范围（HIGH_RISK_SCOPE）、禁用超管（SUPER_ADMIN_ONLY）各一条，对象是那个角色 / 员工；"
      + "一分钟限额按人算（三个人同一分钟各记各的）；不算 ★ 的 403（改自己的角色）不记；角色、范围、超管状态都没变，不发信")
  void 别的星被拒也记() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Staff sa2 = staff("sa", "SA2");
    Cookie saC = login(sa1, OFFICE_IP);
    long star = createRole(saC, uniq("带星"), "ALL", "KH-01", "ZJ-04");
    Staff h1 = hr(saC, "H1");
    Staff h2 = hr(saC, "H2");
    Staff h3 = hr(saC, "H3");
    Cookie c1 = login(h1, OFFICE_IP);
    Cookie c2 = login(h2, OFFICE_IP);
    Cookie c3 = login(h3, OFFICE_IP);
    long mails = count("SELECT COUNT(*) FROM mail_outbox");
    long others = count("SELECT COUNT(*) FROM audit_log WHERE action <> ?", StarRefusalAudit.ACTION);
    long roles = count("SELECT COUNT(*) FROM role");
    String name = jdbc.queryForObject("SELECT name FROM role WHERE id = ?", String.class, star);
    postJson("/api/admin/roles", OFFICE_IP, req("name", uniq("偷加"), "dataScope", "ALL", "perms", List.of("ZJ-04")), c1).andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("HIGH_RISK_PERM"));
    postJson("/api/admin/roles/" + star, OFFICE_IP, req("name", name, "dataScope", "OWN", "perms", List.of("KH-01", "ZJ-04"), "version",
        jdbc.queryForObject("SELECT version FROM role WHERE id = ?", Integer.class, star)), c2)
        .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("HIGH_RISK_SCOPE"));
    postJson("/api/admin/staff/" + sa2.id() + "/disable", OFFICE_IP, req(), c3).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("SUPER_ADMIN_ONLY"));
    JsonNode p = json(starRows(h1.id()).get(0).get("extra"));
    assertThat(p.get("result").asString()).isEqualTo("HIGH_RISK_PERM");
    assertThat(p.get("perms").get(0).asString()).isEqualTo("ZJ-04");
    assertThat(p.get("api").asString()).isEqualTo("POST /api/admin/roles");
    Map<String, Object> s = starRows(h2.id()).get(0);
    assertThat(s).containsEntry("object_type", "role").containsEntry("object_id", String.valueOf(star));
    assertThat(json(s.get("extra")).get("result").asString()).isEqualTo("HIGH_RISK_SCOPE");
    Map<String, Object> d = starRows(h3.id()).get(0);
    assertThat(d).containsEntry("object_type", "staff").containsEntry("object_id", String.valueOf(sa2.id()));
    assertThat(json(d.get("extra")).get("result").asString()).isEqualTo("SUPER_ADMIN_ONLY");
    assertThat(json(d.get("extra")).has("perms")).isFalse();
    assertThat(jdbc.queryForObject("SELECT data_scope FROM role WHERE id = ?", String.class, star)).isEqualTo("ALL");
    assertThat(jdbc.queryForObject("SELECT status FROM staff WHERE id = ?", String.class, sa2.id())).isEqualTo("ACTIVE");
    assertThat(count("SELECT COUNT(*) FROM role")).isEqualTo(roles);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action <> ?", StarRefusalAudit.ACTION)).isEqualTo(others);
    // 不算 ★ 的 403：改自己的角色
    long plain = createRole(saC, uniq("不带星"), "ALL", "KH-01");
    clock.advance(Duration.ofMinutes(2));
    long others2 = count("SELECT COUNT(*) FROM audit_log WHERE action <> ?", StarRefusalAudit.ACTION);
    long mine = count("SELECT role_id FROM staff WHERE id = ?", h1.id());
    postJson("/api/admin/staff/" + h1.id() + "/role", OFFICE_IP, req("roleId", plain), c1).andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("CANNOT_CHANGE_OWN_ROLE"));
    assertThat(count(STAR_ROWS, h1.id())).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action <> ?", StarRefusalAudit.ACTION)).isEqualTo(others2);
    assertThat(count("SELECT role_id FROM staff WHERE id = ?", h1.id())).isEqualTo(mine);
    assertThat(count("SELECT COUNT(*) FROM mail_outbox")).isEqualTo(mails);
  }

  // ---------------------------------------------------------------- 机器检查：403 错误码都要归类

  /** 不算 ★ 的 403（不记"越权·★"）：没权限点的"越权访问"由 AdminInterceptor 另记；别的是登录、本人、审批、测试接口这类规则 */
  static final Set<String> NOT_STAR = Set.of("FORBIDDEN", "PERM_CHANGED", "IP_DENIED", "NOT_ACTIVE", "RESET_EXPIRED", "TEST_ADMIN_FORBIDDEN", "CANNOT_RESET_SELF",
      "CANNOT_CHANGE_OWN_ROLE", StaffService.CANNOT_DISABLE_SELF, "NO_PERMISSION", "SELF_INITIATED", "SELF_CUSTOMER", "NOT_INITIATOR", "TEST_ONLY",
      "TEST_TYPE_IN_PRODUCTION", "TEMPLATE_LOCKED",
      // 客户侧被拒不算 ★（Amos 2026-12-11 裁决第 4 条）：门户账号停用、KYC 补件入口被锁、注册被应急开关关了（AC-01-06，访客被拒）
      "CUSTOMER_DISABLED", "KYC_LOCKED", "REGISTER_PAUSED",
      // 数据范围被拒不算 ★（crm-scope-fix#1）：恢复核对页导入的文件里有客户不在导入人的数据范围，整份拒绝；和别的范围外一样记"越权访问"（不是"越权·★"）
      "IMPORT_OUT_OF_SCOPE");

  /** 扫描结果：问题清单 + 实际抛出的 403 错误码 */
  record Scan(List<String> problems, Set<String> codes403) {}

  /**
   * 用 JDK 自带的 Java 解析器（javac 的语法树，只解析不编译）读源文件，不用正则（PR #20 审查 🟡3：正则漏了全限定名、括号前的空格、子类的 super(...)、
   * 注释里的假匹配）。找出所有抛业务错误的地方：{@code new BizException(...)}（不管写不写包名，含匿名子类）、BizException 子类（含子类的子类）构造里的
   * {@code super(...)}；BizException 自己的构造不算。规则：状态码必须是数字字面量；403 的错误码必须是字面量或字符串常量（本文件或外层类的 X，或别的类的 Y.X；常量按全名存，Y 按嵌套类 → import → 同包 → import x.* → 全名去找；参数或局部变量和常量同名时算"不是常量"），
   * 而且要归类（算 ★ / 不算 ★）；★ 错误码只能用 403 抛（用别的状态抛，被拒时不会记"越权·★"）；解析出错也算问题（不能悄悄跳过一个文件）。
   */
  static Scan scan(Map<String, String> sources) throws IOException {
    JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
    List<String> out = new ArrayList<>();
    Set<String> codes = new TreeSet<>();
    List<JavaFileObject> objs = new ArrayList<>();
    sources.forEach((name, src) -> objs.add(new SimpleJavaFileObject(URI.create("string:///" + name.replace('\\', '/').replace(' ', '_')), JavaFileObject.Kind.SOURCE) {
      @Override
      public CharSequence getCharContent(boolean ignoreEncodingErrors) {
        return src;
      }
    }));
    DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
    JavacTask task = (JavacTask) jc.getTask(null, null, diags, List.of("-proc:none"), null, objs);
    List<CompilationUnitTree> units = new ArrayList<>();
    task.parse().forEach(units::add);
    for (Diagnostic<? extends JavaFileObject> d : diags.getDiagnostics()) {
      if (d.getKind() == Diagnostic.Kind.ERROR) out.add(d.getSource().getName() + "：解析出错（" + d.getMessage(null) + "）");
    }
    SourcePositions pos = Trees.instance(task).getSourcePositions();
    // 第一遍：字符串常量（全名：包名.外层类.内层类.常量名 → 值；两个包里同名的类不会互相盖掉，复审 🟢1）、BizException 的子类（按简单类名，算到不再变）
    Map<String, String> consts = new java.util.HashMap<>();
    Map<String, String> parents = new java.util.HashMap<>();
    for (CompilationUnitTree u : units) {
      new TreeScanner<Void, String>() {
        @Override
        public Void visitClass(ClassTree c, String outer) {
          String name = c.getSimpleName().toString();
          String path = name.isEmpty() ? outer : join(outer, name);
          if (c.getExtendsClause() != null) parents.put(name, last(c.getExtendsClause().toString()));
          for (Tree m : c.getMembers()) {
            if (!name.isEmpty() && m instanceof VariableTree v && v.getModifiers().getFlags().containsAll(Set.of(Modifier.STATIC, Modifier.FINAL))
                && v.getInitializer() instanceof LiteralTree l && l.getValue() instanceof String str) consts.put(path + "." + v.getName(), str);
          }
          return super.visitClass(c, path);
        }
      }.scan(u, pkgOf(u));
    }
    Set<String> subs = new java.util.HashSet<>();
    for (boolean grew = true; grew; ) {
      grew = false;
      for (var e : parents.entrySet()) {
        if ((e.getValue().equals("BizException") || subs.contains(e.getValue())) && subs.add(e.getKey())) grew = true;
      }
    }
    // 第二遍：每个抛出点
    for (CompilationUnitTree u : units) {
      String file = u.getSourceFile().getName();
      String pkg = pkgOf(u);
      List<String> imports = new ArrayList<>();
      for (var im : u.getImports()) if (!im.isStatic()) imports.add(im.getQualifiedIdentifier().toString());
      /** 当前方法、lambda 里的参数和局部变量名（一层一个集合）；同名时它们遮住常量 */
      java.util.Deque<Set<String>> locals = new java.util.ArrayDeque<>();
      new TreeScanner<Void, String>() {
        /** 参数是包名加外层到里层的类名路径（pkg.Outer.Inner），常量从里往外找 */
        @Override
        public Void visitClass(ClassTree c, String outer) {
          String name = c.getSimpleName().toString();
          return super.visitClass(c, name.isEmpty() ? outer : join(outer, name));
        }

        @Override
        public Void visitMethod(com.sun.source.tree.MethodTree m, String cls) {
          return inScope(m, cls);
        }

        @Override
        public Void visitLambdaExpression(com.sun.source.tree.LambdaExpressionTree l, String cls) {
          return inScope(l, cls);
        }

        /** 把这个方法 / lambda 里声明的参数和局部变量（含里面各层代码块）都算进当前一层；只会多报不会漏报 */
        Void inScope(Tree t, String cls) {
          Set<String> names = new java.util.HashSet<>();
          new TreeScanner<Void, Void>() {
            @Override
            public Void visitVariable(VariableTree v, Void x) {
              names.add(v.getName().toString());
              return super.visitVariable(v, x);
            }

            @Override
            public Void visitClass(ClassTree c, Void x) {
              return null;
            }
          }.scan(t, null);
          locals.push(names);
          try {
            return t instanceof com.sun.source.tree.MethodTree m ? super.visitMethod(m, cls) : super.visitLambdaExpression((com.sun.source.tree.LambdaExpressionTree) t, cls);
          } finally {
            locals.pop();
          }
        }

        @Override
        public Void visitNewClass(NewClassTree n, String cls) {
          if (last(n.getIdentifier().toString()).equals("BizException")) check(n, n.getArguments(), cls);
          return super.visitNewClass(n, cls);
        }

        @Override
        public Void visitMethodInvocation(MethodInvocationTree mi, String cls) {
          if (mi.getMethodSelect() instanceof IdentifierTree id && id.getName().contentEquals("super") && cls != null && subs.contains(last(cls))) check(mi, mi.getArguments(), cls);
          return super.visitMethodInvocation(mi, cls);
        }

        void check(Tree at, List<? extends ExpressionTree> args, String cls) {
          String where = file + ":" + u.getLineMap().getLineNumber(pos.getStartPosition(u, at));
          if (args.size() < 2) {
            out.add(where + "：BizException 少了状态码或错误码");
            return;
          }
          ExpressionTree st = args.get(0);
          if (!(st instanceof LiteralTree l && l.getValue() instanceof Integer status)) {
            out.add(where + "：BizException 的状态码要写数字（" + st + "），不然查不出哪些是 403");
            return;
          }
          String code = codeOf(args.get(1), cls);
          // 参数或局部变量和常量同名时，代码里用的是变量（值在运行时才定），不能按常量的值归类
          boolean shadowed = code != null && args.get(1) instanceof IdentifierTree id && locals.stream().anyMatch(s -> s.contains(id.getName().toString()));
          if (shadowed) code = null;
          if (status == 403) {
            if (shadowed) out.add(where + "：403 的错误码要写字面量或字符串常量（" + args.get(1) + " 是参数或局部变量，遮住了同名常量）");
            else if (code == null) out.add(where + "：403 的错误码要写字面量或字符串常量（" + args.get(1) + "）");
            else {
              codes.add(code);
              if (!StarRefusalAudit.STAR_CODES.contains(code) && !NOT_STAR.contains(code))
                out.add(where + "：403 " + code + " 没归类：算 ★ 放进 StarRefusalAudit.STAR_CODES，不算放进 NOT_STAR");
            }
          } else if (code != null && StarRefusalAudit.STAR_CODES.contains(code)) {
            out.add(where + "：★ 错误码 " + code + " 只能用 403 抛（现在是 " + status + "，被拒时不会记\"越权·★\"）");
          }
        }

        String codeOf(ExpressionTree e, String cls) {
          if (e instanceof LiteralTree l && l.getValue() instanceof String str) return str;
          if (e instanceof IdentifierTree id) {
            for (String c = cls; c != null && !c.equals(pkg); c = c.contains(".") ? c.substring(0, c.lastIndexOf('.')) : null) {
              String v = consts.get(c + "." + id.getName());
              if (v != null) return v;
            }
            return null;
          }
          if (e instanceof MemberSelectTree ms) {
            String q = ms.getExpression().toString().replaceAll("<.*>", "").strip();
            String first = q.contains(".") ? q.substring(0, q.indexOf('.')) : q;
            String rest = q.substring(first.length());
            // 按 Java 的找法：本类和外层类里的嵌套类 → 单个 import → 同包 → import x.* → 写的就是全名
            List<String> owners = new ArrayList<>();
            for (String c = cls; c != null && !c.equals(pkg); c = c.contains(".") ? c.substring(0, c.lastIndexOf('.')) : null) owners.add(c + "." + q);
            for (String im : imports) if (last(im).equals(first)) owners.add(im + rest);
            owners.add(join(pkg, q));
            for (String im : imports) if (im.endsWith(".*")) owners.add(im.substring(0, im.length() - 1) + q);
            owners.add(q);
            for (String o : owners) {
              String v = consts.get(o + "." + ms.getIdentifier());
              if (v != null) return v;
            }
          }
          return null;
        }
      }.scan(u, pkg);
    }
    return new Scan(out, codes);
  }

  /** 包名，没有包时是 null */
  static String pkgOf(CompilationUnitTree u) {
    return u.getPackageName() == null ? null : u.getPackageName().toString();
  }

  static String join(String outer, String name) {
    return outer == null || outer.isEmpty() ? name : outer + "." + name;
  }

  static String last(String dotted) {
    String t = dotted.replaceAll("<.*>", "").strip();
    return t.substring(t.lastIndexOf('.') + 1);
  }

  /** 一段代码放进一个类里扫（反例用） */
  static Scan scanOne(String body) throws IOException {
    return scan(Map.of("A.java", "class A { " + body + " }"));
  }

  @Test
  @DisplayName("机器检查（整个生产代码 + 名单，用 Java 解析器读）：每个 403 错误码要么算 ★（StarRefusalAudit.STAR_CODES，被拒记\"越权·★\"），要么在\"不算 ★\"名单里；"
      + "★ 码只能用 403 抛；两个名单不重叠、名单里没有用不到的码（注释里出现的不算用到）")
  void 每个403都归类() throws IOException {
    Map<String, String> sources = new java.util.TreeMap<>();
    try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
      for (Path f : files.filter(x -> x.toString().endsWith(".java")).toList()) sources.put(f.toString(), Files.readString(f));
    }
    assertThat(sources.size()).as("扫到的生产代码文件数").isGreaterThan(50);
    Scan r = scan(sources);
    assertThat(r.problems()).isEmpty();
    assertThat(r.codes403()).contains("HIGH_RISK_ROLE", "SUPER_ADMIN_ONLY", "CANNOT_DISABLE_SELF", "IP_DENIED");
    assertThat(StarRefusalAudit.STAR_CODES).doesNotContainAnyElementsOf(NOT_STAR);
    Set<String> listed = new TreeSet<>(StarRefusalAudit.STAR_CODES);
    listed.addAll(NOT_STAR);
    assertThat(r.codes403()).containsAll(listed);
  }

  @Test
  @DisplayName("机器检查的反例（每条只违反一条规则 / 只试一种绕法）：没归类的 403 码红；常量照值归类（本文件、外层类、别的类的 Y.X，按包名区分同名类；参数或局部变量遮住同名常量红）；错误码是表达式红；状态码不是数字红；"
      + "写全限定名、括号前加空格、匿名子类、子类构造里 super(403, ...)、子类的子类都照样查；★ 码用 409 抛红；注释和字符串里的不算；BizException 自己的构造不算；解析出错红")
  void 机器检查反例() throws IOException {
    assertThat(scanOne("Runnable f = () -> { throw new BizException(403, \"BRAND_NEW\", \"x\"); };").problems()).singleElement().asString().contains("没归类");
    assertThat(scanOne("static final String X = \"HIGH_RISK_ROLE\"; Runnable f = () -> { throw new BizException(403, X, \"x\"); };").problems()).isEmpty();
    assertThat(scanOne("static final String X = \"BRAND_NEW\"; Runnable f = () -> { throw new BizException(403, X, \"x\"); };").problems()).singleElement().asString().contains("没归类");
    assertThat(scan(Map.of("A.java", "class A { static final String X = \"HIGH_RISK_ROLE\"; class In { Runnable f = () -> { throw new BizException(403, X, \"x\"); }; } }")).problems())
        .as("嵌套类用外层类的常量").isEmpty();
    assertThat(scan(Map.of("A.java", "class A { Runnable f = () -> { throw new BizException(403, B.X, \"x\"); }; }", "B.java", "class B { static final String X = \"BRAND_NEW\"; }"))
        .problems()).singleElement().asString().contains("没归类");
    // 复审 🟢1：参数 / 局部变量遮住同名常量；两个包里有同名的类
    assertThat(scanOne("static final String X = \"HIGH_RISK_ROLE\"; java.util.function.Consumer<String> f = X -> { throw new BizException(403, X, \"x\"); };").problems())
        .as("lambda 参数遮住常量").singleElement().asString().contains("遮住了同名常量");
    assertThat(scanOne("static final String X = \"HIGH_RISK_ROLE\"; Runnable f = () -> { String X = \"BRAND_NEW\"; throw new BizException(403, X, \"x\"); };").problems())
        .as("局部变量遮住常量").singleElement().asString().contains("遮住了同名常量");
    assertThat(scanOne("static final String X = \"HIGH_RISK_ROLE\"; Runnable f = () -> { String Y = \"BRAND_NEW\"; throw new BizException(403, X, \"x\"); };").problems())
        .as("别的名字的局部变量不算遮住").isEmpty();
    Map<String, String> twoB = Map.of("p/B.java", "package p; class B { static final String X = \"BRAND_NEW\"; }", "q/B.java", "package q; public class B { public static final String X = \"HIGH_RISK_ROLE\"; }");
    Map<String, String> samePkg = new java.util.HashMap<>(twoB);
    samePkg.put("p/A.java", "package p; class A { Runnable f = () -> { throw new BizException(403, B.X, \"x\"); }; }");
    assertThat(scan(samePkg).problems()).as("同包的 p.B，不是 q.B").singleElement().asString().contains("没归类");
    Map<String, String> imported = new java.util.HashMap<>(twoB);
    imported.put("p/A.java", "package p; import q.B; class A { Runnable f = () -> { throw new BizException(403, B.X, \"x\"); }; }");
    assertThat(scan(imported).problems()).as("import 了 q.B 就用 q.B").isEmpty();
    Map<String, String> fullName = new java.util.HashMap<>(twoB);
    fullName.put("p/A.java", "package p; class A { Runnable f = () -> { throw new BizException(403, q.B.X, \"x\"); }; }");
    assertThat(scan(fullName).problems()).as("写全名 q.B.X").isEmpty();
    assertThat(scanOne("Runnable f = () -> { throw new BizException(403, code(), \"x\"); };").problems()).singleElement().asString().contains("字面量或字符串常量");
    assertThat(scanOne("Runnable f = () -> { throw new BizException(status, \"BRAND_NEW\", \"x\"); };").problems()).singleElement().asString().contains("状态码要写数字");
    assertThat(scanOne("Runnable f = () -> { throw new BizException(403, \"FORBIDDEN\", \"x\"); }; Runnable g = () -> { throw new BizException(409, \"BRAND_NEW\", \"x\"); };").problems()).isEmpty();
    // 审查 🟡3 的几种绕法
    assertThat(scanOne("Runnable f = () -> { throw new app.crm.common.error.BizException(403, \"BRAND_NEW\", \"x\"); };").problems()).as("全限定名").singleElement().asString().contains("没归类");
    assertThat(scanOne("Runnable f = () -> { throw new BizException (403, \"BRAND_NEW\", \"x\"); };").problems()).as("括号前空格").singleElement().asString().contains("没归类");
    assertThat(scanOne("Runnable f = () -> { throw new BizException(\n 403 ,\n \"BRAND_NEW\", \"x\") {}; };").problems()).as("匿名子类、换行").singleElement().asString().contains("没归类");
    assertThat(scan(Map.of("A.java", "class A extends BizException { A() { super(403, \"BRAND_NEW\", \"x\"); } }")).problems()).as("子类 super").singleElement().asString()
        .contains("没归类");
    assertThat(scan(Map.of("A.java", "class A extends B { A() { super(403, \"BRAND_NEW\", \"x\"); } }", "B.java", "class B extends app.crm.common.error.BizException { }"))
        .problems()).as("子类的子类").singleElement().asString().contains("没归类");
    assertThat(scan(Map.of("A.java", "class A extends BizException { A(int s) { super(s, \"X\", \"x\"); } }")).problems()).as("子类把状态码当参数").singleElement().asString()
        .contains("状态码要写数字");
    assertThat(scanOne("Runnable f = () -> { throw new BizException(409, \"HIGH_RISK_ROLE\", \"x\"); };").problems()).as("★ 码不用 403").singleElement().asString().contains("只能用 403");
    Scan c = scanOne("// throw new BizException(403, \"TEMPLATE_LOCKED\", \"x\");\n /* new BizException(403, \"BRAND_NEW\") */ String s = \"new BizException(403, \\\"BRAND_NEW\\\"\";");
    assertThat(c.problems()).as("注释、字符串里的不算问题").isEmpty();
    assertThat(c.codes403()).as("注释里的也不算用到").isEmpty();
    assertThat(scan(Map.of("BizException.java", "class BizException { BizException(int s, String c, String m) { this(s, c, m, null); } }")).problems())
        .as("BizException 自己的构造不算").isEmpty();
    assertThat(scanOne("Runnable f = () -> { throw new BizException(403, \"FORBIDDEN\", \"x\") };").problems()).as("解析出错").anySatisfy(p -> assertThat(p).contains("解析出错"));
  }
}
