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
 *   <li>后台：权限点 XT-09（拦截器先查，这里再查一次）；不能重置自己的；原因必填；要二次确认；没权限的记"越权访问"（单独事务，AC-14-64）。</li>
 *   <li>服务器命令 {@code crm reset-2fa}：经办人、原因都必填，经办人记"服务器命令·姓名"（控制台 root 紧急路径记"服务器命令·控制台 root·姓名"），
 *       另记服务器登录身份（loginuid 对应的用户）和 SSH 公钥指纹（宿主机脚本核对后传进来）。</li>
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

  /** 后台重置（XT-09） */
  @Transactional
  public void byAdmin(AdminContext ctx, long staffId, String reason, boolean confirmed) {
    if (!ctx.has(app.crm.admin.api.Perms.XT_09)) {
      audit.writeAlone(new Entry(ctx.testAdmin() ? new Actor(Audit.ActorType.TEST_ADMIN, null, TestAdmin.NAME) : Actor.staff(ctx.staffId(), ctx.name()),
          AdminAuthService.CATEGORY, "staff", String.valueOf(staffId), "越权访问", null, null,
          Map.of("api", "POST /api/admin/staff/{id}/reset-2fa", "source", "调接口"), ctx.ip(), null, false));
      throw new BizException(403, "FORBIDDEN", "没有权限");
    }
    if (ctx.staffId() == staffId) throw new BizException(403, "CANNOT_RESET_SELF", "不能重置自己的 2FA，请找另一位超管");
    // 对方是超管时只有超管能重置（运维安全复审 🟡5、产品 🟡3，Amos 默认口径）：XT-09 以后可能分给别的角色，不能让他们踢掉超管的全部会话
    StaffAuthRepo.Staff target = repo.byId(staffId);
    if (target != null && "sa".equals(target.roleCode()) && !ctx.superAdmin()) {
      throw new BizException(403, "SUPER_ADMIN_ONLY", "对方是超管，只有超管能重置这位员工的 2FA");
    }
    Reasons.check(reason, "原因必填");
    if (!confirmed) throw new BizException(400, "CONFIRM_REQUIRED", "请先勾选二次确认");
    doReset(staffId, Actor.staff(ctx.staffId(), ctx.name()), reason.strip(), ctx.ip(), Map.of(), ctx.name());
  }

  /**
   * --operator 最多 64 个字（按码点）：经办人写进 audit_log.actor_name VARCHAR(128)，前面还有"服务器命令·控制台 root（未锁定，仅记录）·"，
   * 超长会让写审计失败（PR #13 运维安全审查 🟢5）
   */
  static final int OPERATOR_MAX = 64;
  /** 被拒原因（宿主机脚本给的 why）、命令名写进审计前最多留多少个字 */
  static final int WHY_MAX = 500;
  static final int COMMAND_MAX = 64;

  /**
   * 服务器命令的文字参数（--operator、--reason、admin-init 的 --name）里不许出现的字（PR #14 运维安全审查 🟢1、PR #15 测试审查 🟡3 🟢1）：
   * 控制字符（换行、ESC 等，Cc）、格式字符（方向控制 U+202E、零宽字符等，Cf；**ZWNJ U+200C、ZWJ U+200D 也在里面**，波斯文名字、表情组合会被拒，
   * 经办人都是内部运维，可以接受）、行 / 段分隔符（U+2028、U+2029）、单独的代理码元（Cs）、私用区（Co）、未分配码位（Cn）、
   * 看不见的填充字（韩文 U+3164、U+115F、U+1160、U+FFA0，盲文空白 U+2800）、组合用字形连接符 U+034F。
   * 这些参数写进审计和安全提醒邮件正文：换行能在邮件里伪造出"另一条提醒"，ANSI 转义、方向控制能把终端和界面上的字显示成别的，填充字能让"必填"形同虚设
   */
  static final java.util.regex.Pattern BAD_OPERATOR_CHAR =
      java.util.regex.Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}\\p{Cs}\\p{Co}\\p{Cn}\\u3164\\u115F\\u1160\\uFFA0\\u2800\\u034F]");
  /** 组合附加符最多连着几个（越南文分解写法要 2 个；再多就是 Zalgo 叠字，把上下行盖住） */
  static final int MAX_COMBINING_RUN = 3;
  private static final java.util.regex.Pattern COMBINING_RUN = java.util.regex.Pattern.compile("\\p{M}{" + (MAX_COMBINING_RUN + 1) + ",}");

  /**
   * 判"必填"时当成没写的字（PR #15 运维安全审查 🟢1）：空白、U+0020 以外的 Zs 类空格（U+00A0、U+2000～U+200A、U+3000 等）、
   * 变体选择符 U+FE00～U+FE0F、U+E0100～U+E01EF、高棉文不发音元音 U+17B4 / U+17B5。
   * 选"去掉它们以后要非空"而不是直接拒：名字中间的全角空格（张　三）、不换行空格、表情后面的 U+FE0F 都是正常写法（PR #15 测试审查定的正例），
   * 直接拒会误伤；只由它们组成才等于没填。PR #16 测试审查 🟡2 补了蒙古文变体选择符 U+180B～U+180D、U+180F 和契丹小字填充符 U+16FE4。
   */
  static final java.util.regex.Pattern NOT_COUNTED =
      java.util.regex.Pattern.compile("[\\s\\p{Zs}\\uFE00-\\uFE0F\\x{E0100}-\\x{E01EF}\\u17B4\\u17B5\\u180B-\\u180D\\u180F\\x{16FE4}]");
  private static final java.util.regex.Pattern MARK = java.util.regex.Pattern.compile("\\p{M}");

  /**
   * 去掉 NOT_COUNTED 里的字、再去掉所有组合附加符（\\p{M}）以后是不是空的（PR #16 测试审查 🟡2：只有附加符、没有基础字符的也算没填；
   * Zoë、ệ、李☺️ 都有基础字符，不受影响）
   */
  static boolean blank(String s) {
    return s == null || MARK.matcher(NOT_COUNTED.matcher(s).replaceAll("")).replaceAll("").isEmpty();
  }

  /** 服务器命令的 --operator：必填（按 blank 判）、最多 OPERATOR_MAX 个字、不能有控制 / 格式等字符。reset-2fa、admin-init 共用 */
  static void checkOperator(String operator) {
    if (blank(operator)) throw new BizException(400, "OPERATOR_REQUIRED", "--operator 必填");
    String o = operator.strip();
    if (o.codePointCount(0, o.length()) > OPERATOR_MAX) {
      throw new BizException(400, "OPERATOR_TOO_LONG", "--operator 最多 " + OPERATOR_MAX + " 个字", Map.of("max", OPERATOR_MAX));
    }
    checkChars("OPERATOR_INVALID", "--operator", o);
  }

  /** 服务器命令的文字参数不能有 BAD_OPERATOR_CHAR 里的字、不能连着超过 MAX_COMBINING_RUN 个组合附加符：400 code，带 char（第一个不合格的字） */
  static void checkChars(String code, String label, String value) {
    if (value == null) return;
    java.util.regex.Matcher m = BAD_OPERATOR_CHAR.matcher(value);
    if (m.find()) {
      String cp = String.format("U+%04X", value.codePointAt(m.start()));
      throw new BizException(400, code, label + " 不能有换行、控制字符、方向控制符或看不见的字（发现 " + cp + "）", Map.of("char", cp));
    }
    java.util.regex.Matcher c = COMBINING_RUN.matcher(value);
    if (c.find()) {
      String cp = String.format("U+%04X", value.codePointAt(c.start()));
      throw new BizException(400, code, label + " 不能连着超过 " + MAX_COMBINING_RUN + " 个组合附加符（从 " + cp + " 起）", Map.of("char", cp));
    }
  }

  /**
   * 控制 / 格式等不许的字、过长的组合附加符串换成看得见的 \\uXXXX（BMP 以外的写成 \\u{XXXXX}）；反斜杠本身写成 \\\\
   * （PR #16 测试审查 🟢2：用户自己打的"\\u000A"六个字和真换行转出来的结果要分得开）。
   * 写审计、拼邮件正文前用：被拒的经办人原样记下来，但不能在界面、邮件、终端里伪造出别的内容。
   * 输出里每个反斜杠都开头一个转义，所以同一个值只能转一次（再转一次反斜杠会翻倍），调用的地方都只转一次（MailEscapeTest 核对）。
   */
  static String visible(String s) {
    if (s == null) return null;
    StringBuilder b = new StringBuilder();
    int run = 0;
    for (int c : s.codePoints().toArray()) {
      String ch = new String(Character.toChars(c));
      boolean mark = ch.matches("\\p{M}");
      run = mark ? run + 1 : 0;
      // 不许的字，和连着超过 MAX_COMBINING_RUN 个之后的组合附加符（Zalgo 叠字），都换成 \\uXXXX
      if (c == '\\') b.append("\\\\");
      else if (BAD_OPERATOR_CHAR.matcher(ch).matches() || run > MAX_COMBINING_RUN) b.append(c > 0xFFFF ? String.format("\\u{%X}", c) : String.format("\\u%04X", c));
      else b.appendCodePoint(c);
    }
    return b.toString();
  }

  /**
   * 按字（码点）截到 max 个，截了在末尾加"…"。不把 visible 转出来的 \\uXXXX、\\u{…}、\\\\ 截成半截：落在中间就退到它前面再截
   * （PR #16 测试审查 🟢1）
   */
  static String clip(String s, int max) {
    if (s == null) return null;
    String t = s.strip();
    if (t.codePointCount(0, t.length()) <= max) return t;
    int cut = t.offsetByCodePoints(0, max);
    for (int i = 0; i < cut; ) {
      int len = 1;
      if (t.charAt(i) == '\\' && i + 1 < t.length()) {
        char n = t.charAt(i + 1);
        if (n == '\\') len = 2;
        else if (n == 'u' && i + 2 < t.length() && t.charAt(i + 2) == '{') len = Math.max(t.indexOf('}', i) + 1 - i, 1);
        else if (n == 'u') len = Math.min(6, t.length() - i);
      } else len = Character.charCount(t.codePointAt(i));
      if (i + len > cut) {
        cut = i;
        break;
      }
      i += len;
    }
    return t.substring(0, cut) + "…";
  }

  /** 服务器命令（宿主机脚本已按允许名单核对过身份）。staffRef 是员工号或邮箱 */
  @Transactional
  public long byServerCommand(String staffRef, String operator, String reason, Map<String, String> identity) {
    checkOperator(operator);
    Reasons.check(reason, "--reason 必填");
    // 只由看不见的字组成也算没写（🟢1；后台填的原因走 Reasons.check，不动，交产品定）
    if (blank(reason)) throw new BizException(400, "REASON_REQUIRED", "--reason 必填");
    // --reason 原样进安全提醒邮件正文：和经办人同一套字符检查（PR #15 测试审查 🟡3；后台按钮里填的原因先不管，交产品定）
    checkChars("REASON_INVALID", "--reason", reason.strip());
    StaffAuthRepo.Staff s = staffRef != null && staffRef.matches("\\d+") ? repo.byId(Long.parseLong(staffRef))
        : repo.byEmail(staffRef == null ? "" : staffRef.strip().toLowerCase(Locale.ROOT));
    if (s == null) throw new BizException(404, "NOT_FOUND", "没有这个员工");
    String name = serverActorName(identity, operator);
    doReset(s.id(), new Actor(Audit.ActorType.SERVER_CMD, null, name), reason.strip(), null, identity, name);
    return s.id();
  }

  /**
   * 服务器命令的经办人名字。控制台 root 紧急路径（宿主机脚本按 loginuid = 0 + 真控制台终端认出来，不过允许名单）单独写明，安全提醒里看得出来；
   * 宿主机没锁定 loginuid（没开 --harden-loginuid，默认不开）时 root 能冒充控制台，再写明"未锁定，仅记录"（PR #10 运维安全审查 🔴1）。
   * 只有宿主机明确报 loginuidLocked = yes 才算锁定。
   */
  static String serverActorName(Map<String, String> identity, String operator) {
    boolean console = identity != null && "console-root".equals(identity.get("path"));
    boolean locked = identity != null && "yes".equals(identity.get("loginuidLocked"));
    return "服务器命令·" + (console ? (locked ? "控制台 root·" : "控制台 root（未锁定，仅记录）·") : "") + operator.strip();
  }

  /**
   * 服务器命令被拒（宿主机脚本核对不通过，或 crm-app 认为 --operator 不合格）也记一条（13.4"拒绝·服务器命令"）。
   * 这条一定要写得进去：经办人、命令名、原因按字截短（超长的经办人以前会让写审计失败，宿主机脚本 || true 吞掉，被拒的尝试就没了记录，PR #13 运维安全审查 🟢5）
   */
  @Transactional
  public void serverRefused(String command, String operator, String why, Map<String, String> identity) {
    Map<String, Object> extra = new LinkedHashMap<>(identity);
    extra.put("command", clip(visible(command), COMMAND_MAX));
    extra.put("why", clip(visible(why), WHY_MAX));
    // 控制 / 格式字符先换成 \\uXXXX 再截（PR #14 运维安全审查 🟢1）：actor_name 是普通列，界面、导出里原样显示
    String shown = operator == null ? null : visible(operator.strip());
    String op = blank(operator) ? "（没填）" : clip(shown, OPERATOR_MAX);
    if (!blank(operator) && !shown.equals(operator.strip())) extra.put("operatorEscaped", true);
    if (!blank(operator) && !op.equals(shown)) extra.put("operatorTruncated", true);
    audit.write(new Entry(new Actor(Audit.ActorType.SERVER_CMD, null, "服务器命令·" + op),
        AdminAuthService.CATEGORY, null, null, "拒绝·服务器命令", null, null, extra, null, null, true));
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
        MailText.v(byName) + " 重置了员工 #" + s.id() + "（" + MailText.v(AdminAuthService.maskEmail(s.emailLc())) + "）的 2FA，原因：" + MailText.v(reason) + "\n\n"
            + MailText.v(byName) + " reset the 2FA of staff #" + s.id() + ". Reason: " + MailText.v(reason));
  }
}
