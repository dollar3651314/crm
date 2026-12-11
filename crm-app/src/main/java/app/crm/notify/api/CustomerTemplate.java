package app.crm.notify.api;

import java.util.List;

/**
 * 发给客户的固定邮件（第 2 批：注册验证码、KYC 结果、IB 有新客户）。
 *
 * <p><b>为什么不在 {@link TemplateKey} 里</b>：第 1 批 D3b 的机器检查 M3（{@code TemplateSeedTest}）规定通知模板只能由 V6 的种子写进
 * {@code notify_template}，{@code TemplateStartupCheckTest} 又按 {@link TemplateKey} 的个数核对库里的行数。第 2 批要加的客户邮件，
 * 种子没地方放（V6 已合并且不能改）、行数也不对，所以客户邮件的正文写在这个枚举里（后台改不了，也就没有"模板被改"的审计问题）。
 * 内容改动走代码评审。若产品要客户邮件也能在后台改，需要先改 M3 的规则，见交付说明「待裁决」。
 *
 * <p>客户的语言未知，一封中英双语（和员工邮件同一写法）：主题"中文 / English"，正文中文、空一行、英文。
 * 变量值一律经 {@code SafeText.visible} 转义后填入。
 */
public enum CustomerTemplate {
  /** 注册 / 找回密码的验证码 */
  CUST_CODE("CUST_CODE", List.of("code", "minutes"),
      "【crm】你的验证码：{code}",
      "{code} 是你的 crm 门户验证码，{minutes} 分钟内有效。不是本人操作请忽略这封邮件，也不要转给别人。",
      "Your crm verification code: {code}",
      "{code} is your crm portal verification code. It expires in {minutes} minutes. If this was not you, ignore this email and do not forward it."),
  /** 注册成功（给客户本人） */
  CUST_REGISTERED("CUST_REGISTERED", List.of("customerNo"),
      "【crm】注册成功，客户号 {customerNo}",
      "你的 crm 账户已建好，客户号 {customerNo}。下一步是身份认证，认证通过后才能开户和入金。",
      "Your crm account is ready: {customerNo}",
      "Your crm account is ready. Customer no.: {customerNo}. Next step is identity verification; you can open a trading account and deposit after it is approved."),
  /** IB 有新客户（给上级 IB） */
  CUST_IB_NEW_CUSTOMER("CUST_IB_NEW_CUSTOMER", List.of("customerNo", "promoCode"),
      "【crm】你的推广链接带来新客户 {customerNo}",
      "新客户 {customerNo} 通过你的推广链接注册，可以在 IB 门户查看。推广码：{promoCode}。",
      "You have a new customer {customerNo}",
      "A new customer {customerNo} registered through your promotion link. View it in the IB portal. Promo code: {promoCode}."),
  /** KYC 通过（给客户本人） */
  CUST_KYC_APPROVED("CUST_KYC_APPROVED", List.of("customerNo"),
      "【crm】认证已通过（{customerNo}）",
      "你的身份认证已通过，现在可以开户和入金。客户号：{customerNo}。",
      "Verification approved ({customerNo})",
      "Your identity verification has been approved. You can now open a trading account and deposit. Customer no.: {customerNo}."),
  /** KYC 未通过（给客户本人） */
  CUST_KYC_REJECTED("CUST_KYC_REJECTED", List.of("customerNo", "reason"),
      "【crm】认证未通过（{customerNo}）",
      "你的身份认证未通过，请按门户上写明的原因重新提交。原因：{reason}。客户号：{customerNo}。",
      "Verification not approved ({customerNo})",
      "Your identity verification was not approved. Please resubmit according to the reason shown in the portal. Reason: {reason}. Customer no.: {customerNo}.");

  /** 发件箱里的 kind（审计和运维按它筛信） */
  public final String kind;
  /** 正文里要填的变量（少给一个是代码写错了） */
  public final List<String> vars;
  public final String subjectZh;
  public final String bodyZh;
  public final String subjectEn;
  public final String bodyEn;

  CustomerTemplate(String kind, List<String> vars, String subjectZh, String bodyZh, String subjectEn, String bodyEn) {
    this.kind = kind;
    this.vars = vars;
    this.subjectZh = subjectZh;
    this.bodyZh = bodyZh;
    this.subjectEn = subjectEn;
    this.bodyEn = bodyEn;
  }
}
