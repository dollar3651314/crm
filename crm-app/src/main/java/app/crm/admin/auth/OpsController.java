package app.crm.admin.auth;

import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.nightly.api.NightlyOps;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import app.crm.common.time.ClockConfig;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 服务器命令进容器的入口（技术方案 13.4：宿主机的 {@code crm} 脚本核对执行人，再把结果传进容器，容器里看不到真实登录身份）。
 * 两道关，缺一不可：
 * <ol>
 *   <li>请求必须来自容器自己（127.0.0.1 / ::1）：宿主机脚本用 {@code docker exec} 在 crm-app 容器里发请求；Nginx 只转发 {@code /api/}，
 *       外面到不了 {@code /internal/}。</li>
 *   <li>请求头 {@code X-Crm-Ops} 要等于启动时生成、写在容器里 {@code crm.ops.token-file}（权限 600）的随机令牌——只有能 {@code docker exec} 的人（宿主机 root）读得到。</li>
 * </ol>
 */
@RestController
class OpsController {
  record Reset2faReq(String staff, String operator, String reason, Map<String, String> identity) {}

  record RefusedReq(String command, String operator, String why, Map<String, String> identity) {}

  record BootstrapReq(String email, String name, String operator, Map<String, String> identity) {}

  record NightlyReq(Map<String, String> identity) {}

  record NightlyStatusReq(String day) {}

  record NightlyRerunReq(String day, Integer from, String operator, Map<String, String> identity) {}

  record CertReq(String domain, String notAfter) {}

  record DiskReq(String path, Integer usedPercent) {}

  private final Reset2faService reset;
  private final StaffService staff;
  private final Audit audit;
  private final byte[] token;
  private final TemplateMailer mail;
  private final JdbcTemplate jdbc;
  private final Clock clock;
  private final app.crm.kyc.api.Kyc kyc;
  private final app.crm.monitor.api.Monitor monitor;
  private final NightlyOps nightly;

  OpsController(Reset2faService reset, StaffService staff, Audit audit, TemplateMailer mail, JdbcTemplate jdbc, Clock clock, app.crm.kyc.api.Kyc kyc, NightlyOps nightly,
      app.crm.monitor.api.Monitor monitor, @Value("${crm.ops.token-file:/tmp/crm-ops-token}") String tokenFile) throws IOException {
    this.kyc = kyc;
    this.nightly = nightly;
    this.monitor = monitor;
    this.reset = reset;
    this.staff = staff;
    this.audit = audit;
    this.mail = mail;
    this.jdbc = jdbc;
    this.clock = clock;
    String t = Tokens.newToken();
    Path p = Path.of(tokenFile);
    Files.deleteIfExists(p);
    try {
      Files.createFile(p, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    } catch (UnsupportedOperationException e) {
      Files.createFile(p);
    }
    Files.writeString(p, t);
    this.token = t.getBytes(StandardCharsets.US_ASCII);
  }

  /**
   * 只给同包的测试用：拿这套上下文自己的令牌，不去读文件。
   * 测试里另起的上下文会把文件改写成别的令牌（PR #8、PR #10 两次 CI 红），读 bean 就不受影响。
   */
  String tokenForTests() {
    return new String(token, StandardCharsets.US_ASCII);
  }

  /** 最近一次拉起的夜间链那一轮（异步）；只给同包的测试等它做完，免得它和后面的用例同时跑 */
  private volatile java.util.concurrent.Future<?> lastKick;

  java.util.concurrent.Future<?> lastKickForTests() {
    return lastKick;
  }

  /** 两道关（本机来源 + 令牌）；同包的 {@link RestoreOpsController} 也用它（第 7 批 B7-6、B7-4，OpsController 不再加接口） */
  void check(HttpServletRequest req) {
    boolean local;
    try {
      local = InetAddress.ofLiteral(req.getRemoteAddr()).isLoopbackAddress();
    } catch (IllegalArgumentException | NullPointerException e) {
      local = false;
    }
    String h = req.getHeader("X-Crm-Ops");
    if (!local || h == null || !MessageDigest.isEqual(h.strip().getBytes(StandardCharsets.US_ASCII), token)) {
      throw new BizException(404, "HTTP_404", "没有这个接口");
    }
  }

  /** 宿主机报来的身份字段每个最多留多少个字（转义之后算） */
  static final int IDENTITY_MAX = 128;

  /**
   * 宿主机报来的身份字段：按白名单取；值先过 {@link Reset2faService#visible}（U+202E 之类在审计页面上不生效）再截到 {@link #IDENTITY_MAX} 个字
   * （sudoUser 这类可能取自能伪造的环境变量，PR #15 运维安全审查 🟢3）
   */
  static Map<String, String> identity(Map<String, String> m) {
    Map<String, String> out = new LinkedHashMap<>();
    if (m != null) for (String k : new String[] {"path", "loginUser", "loginUid", "sudoUser", "tty", "sshKeyFingerprint", "loginuidLocked", "invocationId"}) {
      if (!m.containsKey(k)) continue;
      String v = m.get(k);
      out.put(k, v == null ? null : Reset2faService.clip(Reset2faService.visible(v), IDENTITY_MAX - 1));
    }
    return out;
  }

  @PostMapping("/internal/ops/reset-2fa")
  Map<String, Object> reset2fa(@RequestBody Reset2faReq r, HttpServletRequest req) {
    check(req);
    long id;
    try {
      id = reset.byServerCommand(r.staff(), r.operator(), r.reason(), identity(r.identity()));
    } catch (BizException e) {
      refusedOperator(e, "reset-2fa", r.operator(), r.identity());
      throw e;
    }
    return Map.of("ok", true, "staffId", id);
  }

  @PostMapping("/internal/ops/refused")
  Map<String, Object> refused(@RequestBody RefusedReq r, HttpServletRequest req) {
    check(req);
    reset.serverRefused(r.command(), r.operator(), r.why(), identity(r.identity()));
    return Map.of("ok", true);
  }

  /** 首位超管（{@code crm admin-init}）：返回邀请链接，由宿主机脚本打印在 Amos 的终端上 */
  @PostMapping("/internal/ops/bootstrap-admin")
  Map<String, Object> bootstrap(@RequestBody BootstrapReq r, HttpServletRequest req) {
    check(req);
    try {
      return staff.bootstrap(r.email(), r.name(), r.operator(), identity(r.identity()));
    } catch (BizException e) {
      refusedOperator(e, "admin-init", r.operator(), r.identity());
      throw e;
    }
  }

  /**
   * --operator 不合格（没填、超长、有控制 / 格式字符），--reason、--name 有不许的字，被 crm-app 拒掉的，也记一条"拒绝·服务器命令"（宿主机脚本只在它自己拒的时候记；PR #13 运维安全审查 🟢5）。
   * 业务上的拒绝（没有这个员工、已有在职超管等）照旧只回错误，不在这里记
   */
  /** crm-app 拒掉、要记"拒绝·服务器命令"的错误码：经办人没填 / 超长 / 有不许的字，--reason、--name 有不许的字（PR #15 测试审查 🟡3） */
  static final java.util.Set<String> REFUSED_AUDITED = java.util.Set.of("OPERATOR_REQUIRED", "OPERATOR_TOO_LONG", "OPERATOR_INVALID", "REASON_INVALID", "NAME_BAD_CHAR",
      "NIGHTLY_BAD_DAY", "NIGHTLY_BAD_STEP");

  private void refusedOperator(BizException e, String command, String operator, Map<String, String> rawIdentity) {
    if (REFUSED_AUDITED.contains(e.code())) reset.serverRefused(command, operator, e.getMessage(), identity(rawIdentity));
  }

  /**
   * 夜间任务链（{@code crm nightly --from-timer}，技术方案 13.4、7.2）：宿主机脚本已核对是 crm-nightly.service 拉起的。
   * 记一条"系统·定时器"的审计，再让调度线程马上跑一轮（{@link NightlyOps#kick}，异步、带后台任务来源）：前一天的链没开始就开始，已经在跑 / 做完的不重复（同一天一把锁）。
   */
  @PostMapping("/internal/ops/nightly")
  Map<String, Object> nightly(@RequestBody NightlyReq r, HttpServletRequest req) {
    check(req);
    audit.write(new Audit.Entry(new Audit.Actor(Audit.ActorType.SYSTEM, null, "系统·定时器"), "系统", null, null, "夜间任务链", null, Map.of("tasks", NightlyOps.STEPS),
        identity(r.identity()), null, null, false));
    lastKick = nightly.kick();
    return Map.of("ok", true, "tasks", NightlyOps.STEP_NAMES);
  }

  /** {@code crm nightly status <D>}（13.9）：每一步的状态、开始结束时刻、失败原因；只读，不记审计 */
  @PostMapping("/internal/ops/nightly/status")
  NightlyOps.Status nightlyStatus(@RequestBody NightlyStatusReq r, HttpServletRequest req) {
    check(req);
    return nightly.status(day(r.day()));
  }

  /**
   * {@code crm nightly rerun <D> --from <步骤> --operator <姓名>}（13.9）：宿主机脚本已按允许名单核对执行人。经办人"服务器命令·姓名"，另记登录身份；
   * 经办人、日期、步骤不合格 → 400，记"拒绝·服务器命令"；链正在跑、前面的步骤没完成、D 日没过完 → 409，只回错误。
   */
  @PostMapping("/internal/ops/nightly/rerun")
  NightlyOps.Status nightlyRerun(@RequestBody NightlyRerunReq r, HttpServletRequest req) {
    check(req);
    try {
      Reset2faService.checkOperator(r.operator());
      if (r.from() == null) throw new BizException(400, "NIGHTLY_BAD_STEP", "--from 必填（1～" + NightlyOps.STEPS + "）");
      java.time.LocalDate d = day(r.day());
      NightlyOps.Status st = nightly.rerun(d, r.from(), Reset2faService.serverActorName(r.identity(), r.operator()), identity(r.identity()));
      lastKick = nightly.kick();
      return st;
    } catch (BizException e) {
      refusedOperator(e, "nightly rerun", r.operator(), r.identity());
      throw e;
    }
  }

  /** 服务器日：只认 yyyy-MM-dd */
  static java.time.LocalDate day(String s) {
    if (s == null || !s.strip().matches("\\d{4}-\\d{2}-\\d{2}")) throw new BizException(400, "NIGHTLY_BAD_DAY", "日期要写成 2026-12-21 这样");
    try {
      return java.time.LocalDate.parse(s.strip());
    } catch (java.time.format.DateTimeParseException e) {
      throw new BizException(400, "NIGHTLY_BAD_DAY", "日期要写成 2026-12-21 这样");
    }
  }

  /**
   * 证书快到期（{@code crm update} 每分钟查一次，14 天内到期就调这里）：发安全类提醒给 {@code SECURITY_ALERT_EMAILS}，24 小时最多一封。
   * Let's Encrypt 已不再发到期提醒邮件（PR #10 运维安全审查 🟡④），所以由 crm 自己提醒。是否已发过按发件箱里 24 小时内有没有这类信判断（不依赖 Redis）。
   */
  @PostMapping("/internal/ops/cert-expiry")
  Map<String, Object> certExpiry(@RequestBody CertReq r, HttpServletRequest req) {
    check(req);
    String domain = r.domain() == null ? "" : r.domain().strip();
    if (!domain.matches("[A-Za-z0-9.-]{1,253}")) throw new BizException(400, "BAD_DOMAIN", "域名不合法");
    String notAfter = r.notAfter() == null ? null : r.notAfter().strip();
    var now = ClockConfig.utc(clock);
    Long recent = jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind = ? AND created_at > ?", Long.class, CERT_KIND, now.minusHours(24));
    if (recent != null && recent > 0) return Map.of("ok", true, "sent", 0, "throttled", true);
    // 到期时间是宿主机报来的：和别的变量一样由模板渲染时转义、按字截到 80（TemplateKey.VAR_MAX，PR #15 运维安全审查 🟡1）
    int n = mail.alert(TemplateKey.CERT_EXPIRY, notAfter == null ? MailVars.of().put("domain", domain).put("notAfter", "读不到", "unknown")
        : MailVars.of().put("domain", domain).put("notAfter", notAfter));
    return Map.of("ok", true, "sent", n, "throttled", false);
  }

  static final String CERT_KIND = "CERT_EXPIRY";

  /**
   * 磁盘用量（第 6 批 B6-7，技术方案 13.7"磁盘 ≥ 70% → 中级，发 Amos"）：{@code crm update} 每分钟查一次，超过阈值、或之前超过现在降下来时调这里
   * （宿主机记了上次超没超，见 deploy/crm 的 disk_check）。阈值判断、去重（同一路径每小时最多一封）、恢复自动关都在 crm-app（{@code Monitor#disk}）。
   */
  @PostMapping("/internal/ops/disk")
  Map<String, Object> disk(@RequestBody DiskReq r, HttpServletRequest req) {
    check(req);
    String path = r.path() == null ? "" : r.path().strip();
    if (!path.matches("/[A-Za-z0-9._/-]{0,200}")) throw new BizException(400, "BAD_PATH", "路径不合法");
    if (r.usedPercent() == null || r.usedPercent() < 0 || r.usedPercent() > 100) throw new BizException(400, "BAD_PERCENT", "用量要在 0～100 之间");
    return Map.of("ok", true, "over", monitor.disk(path, r.usedPercent()));
  }

  /**
   * 孤儿证件文件核对（{@code crm kyc-orphans}，第 2 轮 🟡10）：只列出、不删除；只返回文件名（随机键）和数量，不碰内容。
   * 删不删、怎么删由人看过清单再决定（项目地图"证件文件"一节）。
   */
  @PostMapping("/internal/ops/kyc-orphans")
  app.crm.kyc.api.Kyc.OrphanReport kycOrphans(HttpServletRequest req) {
    check(req);
    return kyc.orphans();
  }
}
