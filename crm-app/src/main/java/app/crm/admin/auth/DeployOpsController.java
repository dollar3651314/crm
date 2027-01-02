package app.crm.admin.auth;

import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.error.BizException;
import app.crm.monitor.api.Monitor;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 第 8 批 B8-1 服务器工具包全版的入口（新接口放新类，OpsController 不再加方法；关卡同 OpsController：本机来源 + 容器里的随机令牌）。
 * <ul>
 *   <li>{@code /internal/ops/deploy-alerts}：R9"{@code crm update} 告警只写系统日志"——生产配置下 {@code crm update} 的告警（换镜像后不健康、配置被拒、
 *       内存不够、web 被 OOM 杀、临时允许名单没删、编排文件和镜像不配套 compose（crm-a-batch#3#7））先记在宿主机 {@code $CRM_HOME/.ops-queue}，下一次 crm-app 在跑时报进来，
 *       {@link Monitor#serverAlert} 写高级提醒发 Amos（同一类每 UTC 小时一条）。</li>
 *   <li>{@code /internal/ops/server-audit}：{@code crm operators add-temp / remove-temp}、{@code crm rollback}、{@code crm update --resume}、{@code crm set-doc-keys}（#171 审查 🔴1，只记版本号和覆盖与否）、{@code crm update-compose}（crm-a-batch#3#7，新旧校验值、备份名、是否覆盖了本机改动）、{@code crm prune-images --confirm}（crm-ops#1，#356 审查 🟡2：删了几个、删前删后剩余空间）
 *       （技术方案 13.4"加、删、执行都记审计（高危），另发安全类提醒"）：写一条高危审计（经办人"服务器命令·姓名"、带宿主机核对出的登录身份）+ 每次一条高级提醒。
 *       回滚到 B8-1 之前的旧镜像时这个接口不存在（404），宿主机留着这一行，恢复自动更新后补记（审计里的 atUtc 是宿主机记的发生时刻）。</li>
 * </ul>
 * 宿主机报来的字都是数据：类别、命令名按白名单；说明、姓名先转义控制字符再截断（同 {@link Reset2faService#visible}）。
 */
@RestController
class DeployOpsController {
  /**
   * cause 可选（crm-prod-first-start#2）：health 类写明卡在哪、怎么失败的，标题按它写；旧版工具不发、不认识的值都按旧标题（不 400，
   * 否则宿主机的告警队列会卡在这一行）。卡在数据库 / Redis 的另记一类（health-db），和换应用的不在同一小时合并成一条
   */
  record AlertItem(String kind, String detail, String atUtc, String cause) {}

  record AlertsReq(List<AlertItem> alerts) {}

  record AuditReq(String command, String operator, String detail, String atUtc, Map<String, String> identity) {}

  /** 部署告警的类别（宿主机 deploy/crm 的 alert_mail 只用这几个；backup 是 crm backup 报的，第 8 批 B8-2） */
  static final Set<String> ALERT_KINDS = Set.of("health", "config", "busy", "memory", "web", "operators-temp", "backup", "connlimit", "compose");
  /** 记审计的服务器命令（动作名见 {@link #serverAudit}：要写成字面量的三目，机器检查 AuditLabelsTest 才算得出） */
  static final Set<String> AUDIT_COMMANDS = Set.of("operators add-temp", "operators remove-temp", "rollback", "update --resume", "set-doc-keys", "setup", "update-compose", "prune-images");
  /** 一次最多报几条告警（宿主机队列最多留 100 行） */
  static final int ALERTS_MAX = 100;
  static final int DETAIL_MAX = 500;
  static final int OPERATOR_MAX = 32;
  /** 宿主机记的时刻：UTC，"2026-12-23T10:05:00" */
  static final String AT = "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}";

  private final OpsController ops;
  private final Audit audit;
  private final Monitor monitor;

  DeployOpsController(OpsController ops, Audit audit, Monitor monitor) {
    this.ops = ops;
    this.audit = audit;
    this.monitor = monitor;
  }

  @PostMapping("/internal/ops/deploy-alerts")
  Map<String, Object> deployAlerts(@RequestBody AlertsReq r, HttpServletRequest req) {
    ops.check(req);
    List<AlertItem> items = r.alerts() == null ? List.of() : r.alerts();
    if (items.isEmpty() || items.size() > ALERTS_MAX) throw new BizException(400, "BAD_ALERTS", "告警要有 1～" + ALERTS_MAX + " 条");
    for (AlertItem a : items) {
      if (a == null || a.kind() == null || !ALERT_KINDS.contains(a.kind())) throw new BizException(400, "BAD_KIND", "不认识的告警类别");
      if (a.atUtc() == null || !a.atUtc().matches(AT)) throw new BizException(400, "BAD_AT", "时刻要写成 UTC 2026-12-23T10:05:00");
    }
    int raised = 0;
    for (AlertItem a : items) {
      // 同一类每 UTC 小时一条（宿主机每分钟一次 crm update，告警一直在就一直报）
      String from = "backup".equals(a.kind()) ? "crm backup" : "crm update";
      boolean db = "health".equals(a.kind()) && a.cause() != null && a.cause().startsWith("db-") && HEALTH_CAUSES.containsKey(a.cause());
      if (monitor.serverAlert(db ? "health-db" : a.kind(), a.atUtc().substring(0, 13), "服务器告警（" + from + "）：" + titleZh(a.kind(), a.cause()), text(a.detail()))) raised++;
    }
    return Map.of("ok", true, "raised", raised);
  }

  @PostMapping("/internal/ops/server-audit")
  Map<String, Object> serverAudit(@RequestBody AuditReq r, HttpServletRequest req) {
    ops.check(req);
    String c = r.command();
    if (c == null || !AUDIT_COMMANDS.contains(c)) throw new BizException(400, "BAD_COMMAND", "不认识的服务器命令");
    String action = "operators add-temp".equals(c) ? "允许名单·临时加入" : "operators remove-temp".equals(c) ? "允许名单·删除临时" : "rollback".equals(c) ? "回滚版本" : "set-doc-keys".equals(c) ? "写入证件密钥" : "setup".equals(c) ? "填写外部配置" : "update-compose".equals(c) ? "更新编排文件" : "prune-images".equals(c) ? "清理旧镜像" : "恢复自动更新";
    if (r.atUtc() == null || !r.atUtc().matches(AT)) throw new BizException(400, "BAD_AT", "时刻要写成 UTC 2026-12-23T10:05:00");
    String op = r.operator() == null || r.operator().isBlank() ? "（没填）" : Reset2faService.clip(Reset2faService.visible(r.operator().strip()), OPERATOR_MAX);
    String detail = text(r.detail());
    Map<String, Object> extra = new LinkedHashMap<>(OpsController.identity(r.identity()));
    extra.put("command", c);
    extra.put("atUtcOnServer", r.atUtc());
    extra.put("detail", detail);
    audit.write(new Entry(new Actor(Audit.ActorType.SERVER_CMD, null, "服务器命令·" + op), "系统", "server", c, action, null, null, extra, null, detail, true));
    monitor.serverAlert("server-cmd", r.atUtc(), "服务器命令：" + action + "（" + op + "）", detail);
    return Map.of("ok", true);
  }

  private static String text(String s) {
    return s == null ? "" : Reset2faService.clip(Reset2faService.visible(s.strip()), DETAIL_MAX);
  }

  /** health 类按 cause 写的标题（crm-prod-first-start#2，#246 审查 🟡2：以前数据库等不到也写成"换镜像后健康检查没通过"，和正文对不上） */
  static final Map<String, String> HEALTH_CAUSES = Map.of(
      "db-timeout", "数据库 / Redis 等满上限仍不健康，没有换应用",
      "db-exited", "数据库 / Redis 中途变 unhealthy 或退出，没有换应用",
      "app-timeout", "换镜像后应用容器等满上限仍不健康",
      "app-exited", "换镜像后应用容器中途变 unhealthy 或退出");

  static String titleZh(String kind, String cause) {
    if ("health".equals(kind) && cause != null && HEALTH_CAUSES.containsKey(cause)) return HEALTH_CAUSES.get(cause);
    return kindZh(kind);
  }

  static String kindZh(String kind) {
    return switch (kind) {
      case "health" -> "换镜像后健康检查没通过";
      case "config" -> "配置被拒、没有启动";
      case "busy" -> "机器被占用、没有启动";
      case "memory" -> "可用内存不够、没有启动";
      case "web" -> "web 被 OOM 杀或重启过";
      case "operators-temp" -> "临时允许名单还没删";
      case "backup" -> "备份没做成或没传到异地";
      case "connlimit" -> "80 / 443 连接上限不在或装不上";
      case "compose" -> "编排文件和正在跑的镜像不配套";
      default -> kind;
    };
  }
}
