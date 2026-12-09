package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.notify.api.Mail;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 重置员工 2FA（说明书 R-14-11、S-Q57、S-Q58，E-49；技术方案 8.1）。两个入口，做的事一样（同一事务）：
 * 清掉密钥、记重置时刻（满 24 小时没绑好就作废）、作废他全部会话和没用完的登录凭据、高危审计（2FA 只写"已改"）、
 * 给本人发"你的 2FA 已被重置……"、给 {@code SECURITY_ALERT_EMAILS} 发安全提醒。
 * <ul>
 *   <li>后台：只有超管（第 1 批 C 换成权限点 XT-09）；不能重置自己的；原因必填；要二次确认；没权限的记"越权访问"（单独事务，AC-14-64）。</li>
 *   <li>服务器命令 {@code crm reset-2fa}：经办人、原因都必填，经办人记"服务器命令·姓名"，另记服务器登录身份和 SSH 公钥指纹（宿主机脚本核对后传进来）。</li>
 * </ul>
 */
@Service
public class Reset2faService {
  private final StaffAuthRepo repo;
  private final Audit audit;
  private final Mail mail;
  private final Clock clock;

  Reset2faService(StaffAuthRepo repo, Audit audit, Mail mail, Clock clock) {
    this.repo = repo;
    this.audit = audit;
    this.mail = mail;
    this.clock = clock;
  }

  /** 后台超管重置 */
  @Transactional
  public void byAdmin(AdminContext ctx, long staffId, String reason, boolean confirmed) {
    if (!ctx.superAdmin()) {
      audit.writeAlone(new Entry(ctx.testAdmin() ? new Actor(Audit.ActorType.TEST_ADMIN, null, TestAdmin.NAME) : Actor.staff(ctx.staffId(), ctx.name()),
          AdminAuthService.CATEGORY, "staff", String.valueOf(staffId), "越权访问", null, null,
          Map.of("api", "POST /api/admin/staff/{id}/reset-2fa", "source", "调接口"), ctx.ip(), null, false));
      throw new BizException(403, "FORBIDDEN", "没有权限");
    }
    if (ctx.staffId() == staffId) throw new BizException(403, "CANNOT_RESET_SELF", "不能重置自己的 2FA，请找另一位超管");
    if (reason == null || reason.isBlank()) throw new BizException(400, "REASON_REQUIRED", "原因必填");
    if (!confirmed) throw new BizException(400, "CONFIRM_REQUIRED", "请先勾选二次确认");
    doReset(staffId, Actor.staff(ctx.staffId(), ctx.name()), reason.strip(), ctx.ip(), Map.of(), ctx.name());
  }

  /** 服务器命令（宿主机脚本已按允许名单核对过身份）。staffRef 是员工号或邮箱 */
  @Transactional
  public long byServerCommand(String staffRef, String operator, String reason, Map<String, String> identity) {
    if (operator == null || operator.isBlank()) throw new BizException(400, "OPERATOR_REQUIRED", "--operator 必填");
    if (reason == null || reason.isBlank()) throw new BizException(400, "REASON_REQUIRED", "--reason 必填");
    StaffAuthRepo.Staff s = staffRef != null && staffRef.matches("\\d+") ? repo.byId(Long.parseLong(staffRef))
        : repo.byEmail(staffRef == null ? "" : staffRef.strip().toLowerCase(Locale.ROOT));
    if (s == null) throw new BizException(404, "NOT_FOUND", "没有这个员工");
    String name = "服务器命令·" + operator.strip();
    doReset(s.id(), new Actor(Audit.ActorType.SERVER_CMD, null, name), reason.strip(), null, identity, name);
    return s.id();
  }

  /** 服务器命令被拒（宿主机脚本核对不通过）也记一条（13.4"拒绝·服务器命令"） */
  @Transactional
  public void serverRefused(String command, String operator, String why, Map<String, String> identity) {
    Map<String, Object> extra = new LinkedHashMap<>(identity);
    extra.put("command", command);
    extra.put("why", why);
    audit.write(new Entry(new Actor(Audit.ActorType.SERVER_CMD, null, "服务器命令·" + (operator == null || operator.isBlank() ? "（没填）" : operator.strip())),
        AdminAuthService.CATEGORY, null, null, "拒绝·服务器命令", null, null, extra, null, null, true));
  }

  /** 服务器上的应急操作（crm operators add-temp / remove-temp，宿主机已按"控制台 root"三条核对）：记高危审计、发安全类提醒（13.4） */
  @Transactional
  public void serverEvent(String command, String operator, Map<String, String> identity) {
    String cmd = command == null ? "" : command.strip();
    if (!cmd.startsWith("operators add-temp") && !cmd.equals("operators remove-temp")) throw new BizException(400, "BAD_COMMAND", "不认识的命令");
    String who = "服务器命令·控制台 root" + (operator == null || operator.isBlank() ? "" : "·" + operator.strip());
    Map<String, Object> extra = new LinkedHashMap<>(identity);
    extra.put("command", cmd);
    audit.write(new Entry(new Actor(Audit.ActorType.SERVER_CMD, null, who), AdminAuthService.CATEGORY, null, null, "应急·" + cmd, null, null, extra, null, null, true));
    mail.securityAlert("E49_ALERT", "【安全提醒】服务器应急操作 / Server emergency operation",
        who + " 在服务器上执行了 crm " + cmd + "（控制台 root 应急入口）。不是你本人操作请马上检查服务器。\n\n"
            + who + " ran crm " + cmd + " on the server via the console root emergency path.");
  }

  private void doReset(long staffId, Actor actor, String reason, String ip, Map<String, String> identity, String byName) {
    StaffAuthRepo.Staff s = repo.byIdForUpdate(staffId);
    if (s == null) throw new BizException(404, "NOT_FOUND", "没有这个员工");
    if (!"ACTIVE".equals(s.status())) throw new BizException(409, "NOT_ACTIVE", "只能重置在职员工的 2FA");
    LocalDateTime now = ClockConfig.utc(clock);
    repo.reset2fa(s.id(), now);
    repo.revokeAll(s.id(), now);
    repo.useAllTickets(s.id(), now);
    audit.write(new Entry(actor, AdminAuthService.CATEGORY, "staff", String.valueOf(s.id()), "重置 2FA", Map.of("2fa", "已绑定"),
        Map.of("2fa", Audit.CHANGED), identity.isEmpty() ? null : identity, ip, reason, true));
    mail.enqueue("E49_RESET", s.email(), "你的 2FA 已被重置 / Your 2FA has been reset",
        "你的 crm 内部后台 2FA 已被重置，下次登录要先验邮箱验证码、再重新绑定（24 小时内要绑好，过期要再找超管重置）。不是你申请的请马上联系超管。\n\n"
            + "Your 2FA for the crm admin console has been reset. Next time you sign in, verify your email and bind a new authenticator "
            + "within 24 hours. If you did not request this, contact a super admin immediately.");
    mail.securityAlert("E49_ALERT", "【安全提醒】员工 2FA 被重置 / Staff 2FA reset",
        byName + " 重置了员工 #" + s.id() + "（" + AdminAuthService.maskEmail(s.emailLc()) + "）的 2FA，原因：" + reason + "\n\n"
            + byName + " reset the 2FA of staff #" + s.id() + ". Reason: " + reason);
  }
}
