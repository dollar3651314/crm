package app.crm.admin.auth;

/**
 * 拼进邮件正文的用户输入（员工名、经办人、原因、角色名、邮箱、宿主机报来的值）一律先过 {@link #v}（PR #15 运维安全审查 🟡1）：
 * 换行、U+2028 / U+2029、控制字符、方向控制符和零宽字符等换成看得见的 \\uXXXX（和 {@link Reset2faService#visible} 同一套）。
 * 不改输入规则（后台填的原因能不能有换行由产品定），只管"进了邮件就伪造不出另一段提醒、显示不成别的字"。
 * 模板自己写的换行不受影响：只转义拼进去的那一段。
 */
final class MailText {
  private MailText() {}

  static String v(Object s) {
    return Reset2faService.visible(String.valueOf(s));
  }
}
