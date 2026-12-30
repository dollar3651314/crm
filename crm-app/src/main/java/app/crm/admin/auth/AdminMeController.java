package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.LoginOnly;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeSet;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 登录后的"我是谁"：顶栏、前端判断有没有登录，并按返回的权限点显示菜单和按钮（R-31-01）。
 * simMailbox：显不显示"模拟邮箱（仅测试环境）"菜单（crm-sim-mailbox#1：非生产 + 超管）；simConsole：显不显示"测试环境（模拟入金 / 交易）"菜单（crm-sim-console#1，同样条件）。
 * version：当前跑的提交号前 8 位，只给超管（crm-regression-fix-b）。
 * dataScope 是本人角色上的数据范围（第 1 批 D4-a1；列表上方"数据范围：名下"那行提示用），测试管理员按 OWN。
 */
@RestController
class AdminMeController {
  /** 模拟邮箱页（crm-sim-mailbox#1）：只在非生产注册；生产里没有这个 Bean */
  private final org.springframework.beans.factory.ObjectProvider<SimMailboxController> simMailbox;

  /** 测试环境页（crm-sim-console#1）：只在非生产注册；生产里没有这个 Bean */
  private final org.springframework.beans.factory.ObjectProvider<SimConsoleController> simConsole;

  /** 当前版本：提交号前 8 位（镜像构建时的 CRM_REVISION，见 crm-app/Dockerfile）；本机构建没有，为 null */
  private final String version;

  /** 测试里直接 new 的（SimMailboxProdTest、SimConsoleProdTest）：没有版本号 */
  AdminMeController(org.springframework.beans.factory.ObjectProvider<SimMailboxController> simMailbox,
      org.springframework.beans.factory.ObjectProvider<SimConsoleController> simConsole) {
    this(simMailbox, simConsole, "");
  }

  @org.springframework.beans.factory.annotation.Autowired
  AdminMeController(org.springframework.beans.factory.ObjectProvider<SimMailboxController> simMailbox,
      org.springframework.beans.factory.ObjectProvider<SimConsoleController> simConsole,
      @org.springframework.beans.factory.annotation.Value("${CRM_REVISION:}") String revision) {
    this.simMailbox = simMailbox;
    this.simConsole = simConsole;
    this.version = shortRevision(revision);
  }

  /** 只认 7～40 位小写十六进制的提交号，取前 8 位；别的（空、本机随手设的值）一律当没有 */
  static String shortRevision(String revision) {
    String r = revision == null ? "" : revision.strip();
    return r.matches("[0-9a-f]{7,40}") ? r.substring(0, Math.min(8, r.length())) : null;
  }

  @LoginOnly
  @GetMapping("/api/admin/me")
  Map<String, Object> me(HttpServletRequest req) {
    AdminContext c = AdminContext.of(req);
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("staffId", c.staffId());
    m.put("name", c.name());
    m.put("superAdmin", c.superAdmin());
    m.put("testAdmin", c.testAdmin());
    m.put("perms", new TreeSet<>(c.effectivePerms()));
    m.put("dataScope", c.dataScope().name());
    // 模拟邮箱（仅测试环境）菜单：这个环境有这个接口（非生产）且本人是超管才显示；生产、非超管一律 false
    SimMailboxController sim = simMailbox.getIfAvailable();
    m.put("simMailbox", c.superAdmin() && sim != null && sim.enabled());
    SimConsoleController console = simConsole.getIfAvailable();
    m.put("simConsole", c.superAdmin() && console != null && console.enabled());
    // 当前版本（crm-regression-fix-b：测试经理验收时核对测试服跑的是哪个提交）：只给超管；没有 /api/admin/version 这个接口（没声明权限点的路径一律 403）
    if (c.superAdmin()) m.put("version", version);
    return m;
  }
}
