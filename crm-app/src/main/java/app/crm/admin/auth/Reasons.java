package app.crm.admin.auth;

import app.crm.common.error.BizException;
import app.crm.common.text.SafeText;
import java.util.Map;
import java.util.regex.Matcher;

/**
 * 后台填的"原因"（禁用、恢复、改角色、新建 / 重发邀请、重置 2FA、角色增改停用、改通知模板；审批的驳回、挂起原因在 ApprovalAdminService 照同样的换行和字数规则）。
 * 规则（Amos 2026-12-11）：
 * <ul>
 *   <li>必填，最多 {@link #MAX} 个字，按字（Unicode 码点）数，😀 算 1 个（审计表 {@code audit_log.reason} 是 VARCHAR(500)，按字符算）。</li>
 *   <li><b>可以换行</b>：\r\n 先换成 \n（换行算 1 个字），审计、邮件都用整理后的。</li>
 *   <li>邮件里换行和别的看不见的字照样转成看得见的 \u000A、\u202E……（{@link SafeText#visible}，伪造不出一行"【安全提醒】"）；页面上按换行显示（前端 Bidi multiline）。</li>
 *   <li>别的字符规则各处照旧，这次不动：员工、角色、重置 2FA 的原因不过字符检查（PR #15 定的"后台输入规则不变"，靠邮件转义、页面显示控制符兜住，MailEscapeTest）；
 *       改通知模板的原因、审批的驳回 / 挂起原因不许控制字符、方向控制、零宽字符（以前就不许），只是换行现在可以了。</li>
 * </ul>
 * 前端输入框是同一个上限（web/admin/src/config/limits.ts 的 REASON_MAX，C108 前后端同一上限；limits.test.tsx 核对两边一致，RoleAdminTest 核对和审计表 reason 列一致）。
 * 以前没有上限：超过 500 字写审计时数据库报错，整个回滚、回 500（PR #12 运维安全审查 🟢4）。
 * 服务器命令的 --reason 另外不许换行（Reset2faService.byServerCommand）。
 */
final class Reasons {
  static final int MAX = 500;

  private Reasons() {}

  /**
   * 原因为空 → 400 REASON_REQUIRED（提示用 requiredMessage）；整理后超过 MAX 个字 → 400 REASON_TOO_LONG。
   * 返回整理好的原因（\r\n 换成 \n、去掉首尾空白）：写审计、发邮件都用它。
   */
  static String check(String reason, String requiredMessage) {
    if (reason == null || reason.isBlank()) throw new BizException(400, "REASON_REQUIRED", requiredMessage);
    String r = reason.replace("\r\n", "\n").strip();
    if (r.codePointCount(0, r.length()) > MAX) {
      throw new BizException(400, "REASON_TOO_LONG", "原因最多 " + MAX + " 个字", Map.<String, Object>of("max", MAX));
    }
    return r;
  }

  /**
   * 再查字符（改通知模板的原因用，以前就有）：换行可以；单独的 \r 和别的控制字符、方向控制、零宽字符、连着超过 3 个组合附加符 → 400 REASON_INVALID，带 char。
   * r 是 {@link #check} 整理过的。
   */
  static void checkChars(String r) {
    String oneLine = r.replace('\n', ' ');
    Matcher m = SafeText.BAD_CHAR.matcher(oneLine);
    Matcher c = SafeText.COMBINING_RUN.matcher(oneLine);
    int at = m.find() ? m.start() : c.find() ? c.start() : -1;
    if (at >= 0) {
      String cp = String.format("U+%04X", oneLine.codePointAt(at));
      throw new BizException(400, "REASON_INVALID", "原因里不能有控制字符、方向控制符、看不见的字或叠在一起的附加符（可以换行；发现 " + cp + "）",
          Map.<String, Object>of("char", cp));
    }
  }
}
