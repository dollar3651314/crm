package app.crm.notify.api;

import app.crm.common.text.SafeText;
import app.crm.notify.internal.MailOutbox;
import app.crm.notify.internal.TemplateRepo;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 发邮件的唯一入口（第 1 批 D3b，原来的 {@code Mail}）：按模板键取当前版本的中英模板，变量值一律转义后填进去，往发件箱排一封（和业务同一事务）。
 * 只有这个类能调 {@link MailOutbox}（机器检查 M1）；业务代码拼不出自定义正文。
 * <ul>
 *   <li>{@link #send}：发给员工本人（邀请、验证码、2FA 已重置 / 已重新绑定）。</li>
 *   <li>{@link #alert}：安全类提醒，发给 {@code SECURITY_ALERT_EMAILS} 里的每个地址（只从环境变量读，后台改不了，11.1、G-4）；没配就不发、记 ERROR。</li>
 *   <li>{@link #alertList}：发给提醒邮箱某一类的收件人（B147 时钟告警，E-40）。</li>
 *   <li>{@link #templateChanged}：模板被改的提醒，<b>正文写死在这里、不走模板表</b>（D3 方案 Q5、攻击者走查：后台账号被盗也改不了这封信）。</li>
 * </ul>
 * 一封信中英双语（Q3，员工表还没有语言列）：主题 = 中文主题 + " / " + 英文主题，正文 = 中文正文 + 空一行 + 英文正文。
 * 两种语言来自同一次保存（一条 SQL 取当前版本的两行，K7）。
 */
@Component
public final class TemplateMailer {
  private static final Logger log = LoggerFactory.getLogger(TemplateMailer.class);
  public static final String TEMPLATE_CHANGED_KIND = "TEMPLATE_CHANGED";

  private final MailOutbox outbox;
  private final TemplateRepo repo;
  private final List<String> securityAlertEmails;

  public TemplateMailer(MailOutbox outbox, TemplateRepo repo, @Value("${crm.security-alert-emails:}") String alertEmails) {
    this.outbox = outbox;
    this.repo = repo;
    this.securityAlertEmails = Arrays.stream(alertEmails.split("[,，;\\s]+")).map(String::strip).filter(s -> s.contains("@")).toList();
  }

  /** 渲染好的一封（主题、正文） */
  public record Rendered(String subject, String body) {}

  /** 用当前版本渲染（调用方给齐这个模板的全部变量，少给一个是代码写错了，抛 IllegalStateException） */
  Rendered render(TemplateKey key, MailVars vars) {
    for (String n : key.vars()) if (!vars.names().contains(n)) throw new IllegalStateException(key + " 少了变量 " + n);
    Map<String, TemplateRepo.Row> cur = repo.current(key.name());
    TemplateRepo.Row zh = cur.get("zh");
    TemplateRepo.Row en = cur.get("en");
    if (zh == null || en == null) throw new IllegalStateException("通知模板 " + key + " 缺中文或英文（V6 种子没跑？）");
    return compose(key, zh.subject(), zh.body(), en.subject(), en.body(), vars);
  }

  /** 按给的中英模板渲染（预览也用这里，和真发信同一段代码）；发给员工本人的正文后面加固定的一句（TemplateText.withTail） */
  static Rendered compose(TemplateKey key, String zhSubject, String zhBody, String enSubject, String enBody, MailVars vars) {
    String s = TemplateText.render(zhSubject, n -> key.vars().contains(n) ? vars.get(n, "zh") : null) + " / "
        + TemplateText.render(enSubject, n -> key.vars().contains(n) ? vars.get(n, "en") : null);
    String b = section(key, zhBody, vars, "zh") + "\n\n" + section(key, enBody, vars, "en");
    return new Rendered(s, b);
  }

  /** 整封信正文里一种语言的那一段：渲染 + 固定结尾。预览按它的长度算固定结尾在整封信里的位置（灰显按位置，不按文字找） */
  static String section(TemplateKey key, String body, MailVars vars, String lang) {
    return TemplateText.withTail(key, TemplateText.render(body, n -> key.vars().contains(n) ? vars.get(n, lang) : null), lang);
  }

  /** 发给员工本人或客户本人（客户邮件的正文在同一个模板表里，Amos 2026-12-11 裁决） */
  public void send(TemplateKey key, String to, MailVars vars) {
    if (key.audience == TemplateKey.Audience.SECURITY) throw new IllegalArgumentException(key + " 是安全提醒，用 alert");
    if ("CUSTOMER_NOTICE".equals(key.recipients())) throw new IllegalArgumentException(key + " 只发站内信，用 Templates.renderNotice");
    Rendered r = render(key, vars);
    outbox.enqueueRaw(key.kind, to, r.subject(), r.body());
  }

  /** 安全类提醒：发给 SECURITY_ALERT_EMAILS 里的每个地址，返回发了几封 */
  public int alert(TemplateKey key, MailVars vars) {
    if (key.audience != TemplateKey.Audience.SECURITY) throw new IllegalArgumentException(key + " 不是安全提醒，用 send");
    Rendered r = render(key, vars);
    // 没配收件人（只可能在非生产：生产没填拒绝启动）时一封都发不出去，记 ERROR 让人看得见（PR #8 运维安全 🟡4）
    if (securityAlertEmails.isEmpty()) log.error("没有安全类提醒收件人（SECURITY_ALERT_EMAILS 为空）：{} 这封提醒没发出去", key.kind);
    for (String to : securityAlertEmails) outbox.enqueueRaw(key.kind, to, r.subject(), r.body());
    return securityAlertEmails.size();
  }

  /** 能用 {@link #sendTracked} 发给指定地址的模板（只有提醒邮箱的测试邮件，第 1 批 D4-c） */
  static final java.util.Set<TemplateKey> TRACKED = java.util.EnumSet.of(TemplateKey.ALERT_TEST);
  /** 能用 {@link #alertAlso} 在安全提醒收件人之外再发给几个地址的模板（"提醒收件人被改"，技术方案 4.9：同时发给改之前的收件人；"系统参数被改"同时发给全部在职超管，#225 审查 🟡1） */
  static final java.util.Set<TemplateKey> ALSO = java.util.EnumSet.of(TemplateKey.ALERT_CHANGED, TemplateKey.PARAM_CHANGED);

  /**
   * 按模板发给一个指定地址，返回发件箱那封信的 id（第 1 批 D4-c：提醒邮箱的测试邮件，页面按这个 id 取发件箱的最终状态）。
   * 只许 {@link #TRACKED} 里的模板（正文只读），和业务同一事务。
   */
  public long sendTracked(TemplateKey key, String to, MailVars vars) {
    if (!TRACKED.contains(key)) throw new IllegalArgumentException(key + " 不能发给指定地址，用 send / alert");
    if (to == null || !to.contains("@")) throw new IllegalArgumentException("收件地址不对");
    Rendered r = render(key, vars);
    return outbox.enqueueRaw(key.kind, to.strip(), r.subject(), r.body());
  }

  /**
   * 安全类提醒，收件人 = {@code SECURITY_ALERT_EMAILS} 加上 also 里的地址（第 1 批 D4-c，技术方案 4.9"改提醒收件人也发安全类提醒，并且同时发给改之前的收件人"）。
   * 只许 {@link #ALSO} 里的模板；地址按小写去重、不像邮箱的丢掉，安全提醒收件人在前。返回发了几封。
   */
  public int alertAlso(TemplateKey key, java.util.Collection<String> also, MailVars vars) {
    if (!ALSO.contains(key)) throw new IllegalArgumentException(key + " 只能发给安全提醒收件人，用 alert");
    Rendered r = render(key, vars);
    if (securityAlertEmails.isEmpty()) log.error("没有安全类提醒收件人（SECURITY_ALERT_EMAILS 为空）：{} 只发给了改之前的收件人", key.kind);
    java.util.Map<String, String> to = new java.util.LinkedHashMap<>();
    for (String t : securityAlertEmails) to.putIfAbsent(t.strip().toLowerCase(java.util.Locale.ROOT), t.strip());
    if (also != null) for (String t : also) if (t != null && t.contains("@")) to.putIfAbsent(t.strip().toLowerCase(java.util.Locale.ROOT), t.strip());
    for (String t : to.values()) outbox.enqueueRaw(key.kind, t, r.subject(), r.body());
    return to.size();
  }

  /** 能用 {@link #alertList} 发给提醒邮箱某一类收件人的模板（只读模板；B147 时钟告警，说明书 32 的 E-40；B5-5 返佣提醒；B6-1 夜间任务链；B6-2 对账差异；B6-7 运行监控；B6-10 资金单待人工 E-43） */
  static final java.util.Set<TemplateKey> LIST = java.util.EnumSet.of(TemplateKey.CLOCK_ALERT, TemplateKey.REBATE_ALERT, TemplateKey.NIGHTLY_ALERT,
      TemplateKey.RECON_DIFF, TemplateKey.MONITOR_ALERT, TemplateKey.FUND_ALERT, TemplateKey.RESTORE_PENDING);

  /**
   * 发给"设置 › 提醒邮箱"里某一类的收件人（调用方经 {@code alert.api.AlertRecipients} 取地址传进来），和业务同一事务、立即排进发件箱（"高级，立即发"，TZ-6）。
   * 只许 {@link #LIST} 里的模板；地址按小写去重、不像邮箱的丢掉。这一类一个收件人都没有时一封不发、记 ERROR（每类至少 1 个由提醒邮箱页面保证）。返回发了几封。
   */
  public int alertList(TemplateKey key, java.util.Collection<String> to, MailVars vars) {
    if (!LIST.contains(key)) throw new IllegalArgumentException(key + " 不能发给提醒邮箱，用 send / alert");
    Rendered r = render(key, vars);
    java.util.Map<String, String> addrs = new java.util.LinkedHashMap<>();
    if (to != null) for (String t : to) if (t != null && t.contains("@")) addrs.putIfAbsent(t.strip().toLowerCase(java.util.Locale.ROOT), t.strip());
    if (addrs.isEmpty()) log.error("提醒邮箱这一类没有收件人：{} 这封提醒没发出去", key.kind);
    for (String t : addrs.values()) outbox.enqueueRaw(key.kind, t, r.subject(), r.body());
    return addrs.size();
  }

  public static final String TEMPLATE_CHECK_KIND = "TEMPLATE_CHECK";

  /**
   * 启动检查发现模板有"不影响发信"的问题（网址、展开后太长、看不见的字……；PR #19 复审 🟡3，Amos 2026-12-11 按默认）时的安全提醒。
   * <b>正文写死在这里、不走模板表</b>；只写模板键、哪个字段、问题代码，不写问题的原文（比如正文里的网址不再转发一遍）。收件人同 {@link #alert}。返回发了几封。
   */
  public int templateCheckWarning(List<String> where) {
    StringBuilder zh = new StringBuilder("应用启动时发现通知模板有问题（不影响发信，已照常启动）。可能有人没经过后台直接改了库里的模板：");
    StringBuilder en = new StringBuilder("On startup the app found problems in the notification templates (mail still goes out; the app started). Someone may have changed them in the database directly:");
    int n = 0;
    for (String w : where) {
      if (++n > 50) {
        zh.append("\n……（还有 ").append(where.size() - 50).append(" 处，见应用日志）");
        en.append("\n... (").append(where.size() - 50).append(" more, see the app log)");
        break;
      }
      String x = v(w, 200);
      zh.append("\n· ").append(x);
      en.append("\n· ").append(x);
    }
    zh.append("\n请超管在后台打开这些模板改好并保存（会记审计），或者查清是谁直接改了库。");
    en.append("\nAsk a super admin to open these templates in the admin console, fix and save them (audited), or find out who changed the database.");
    String subject = "【安全提醒】通知模板有问题 / Notification templates need attention";
    String body = zh + "\n\n" + en;
    if (securityAlertEmails.isEmpty()) log.error("没有安全类提醒收件人（SECURITY_ALERT_EMAILS 为空）：{} 这封提醒没发出去", TEMPLATE_CHECK_KIND);
    for (String to : securityAlertEmails) outbox.enqueueRaw(TEMPLATE_CHECK_KIND, to, subject, body);
    return securityAlertEmails.size();
  }

  /** 改了的一个字段：名字（zh.subject……）、改前、改后 */
  public record Change(String field, String before, String after) {}

  /**
   * 模板被改的安全提醒（固定正文，不可编辑）：谁、改了哪个模板、第几版、原因，附改了的字段的改前改后（转义，每段最多 {@link #CHANGE_MAX} 个字，超了注明全文见审计日志）。
   * 收件人同 {@link #alert}。返回发了几封。
   */
  public int templateChanged(String operator, TemplateKey key, int version, String reason, List<Change> changes) {
    String op = v(operator, 128);
    String why = v(reason, 500);
    StringBuilder zh = new StringBuilder();
    StringBuilder en = new StringBuilder();
    zh.append(op).append(" 改了通知模板「").append(key.nameZh).append("」（").append(key.name()).append("，第 ").append(version).append(" 版），原因：").append(why)
        .append("\n改了的地方（换行显示成 \\u000A）：");
    en.append(op).append(" changed the notification template \"").append(key.nameEn).append("\" (").append(key.name()).append(", version ").append(version)
        .append("). Reason: ").append(why).append("\nChanges (line breaks are shown as \\u000A):");
    // 改前改后每段最多 CHANGE_MAX 个字（PR #19 测试审查 🟡1：原来每段 4000 字、中英各写一遍，四个字段都写满时提醒正文超过发件箱的列，保存整笔 500）；
    // 截掉的写明"全文见审计日志"（审计里存着完整的改前改后）
    for (Change c : changes) {
      zh.append("\n· ").append(fieldName(c.field(), 0)).append(" 改前：").append(cut(c.before(), 0)).append("\n  改后：").append(cut(c.after(), 0));
      en.append("\n· ").append(fieldName(c.field(), 1)).append(" before: ").append(cut(c.before(), 1)).append("\n  after: ").append(cut(c.after(), 1));
    }
    zh.append("\n不是你们知道的改动，请马上在后台的审计日志里看是谁改的，并把模板改回去。");
    en.append("\nIf you did not expect this change, check the audit log right away and change the template back.");
    String subject = "【安全提醒】通知模板被改 / Notification template changed";
    String body = zh + "\n\n" + en;
    if (securityAlertEmails.isEmpty()) log.error("没有安全类提醒收件人（SECURITY_ALERT_EMAILS 为空）：{} 这封提醒没发出去", TEMPLATE_CHANGED_KIND);
    for (String to : securityAlertEmails) outbox.enqueueRaw(TEMPLATE_CHANGED_KIND, to, subject, body);
    return securityAlertEmails.size();
  }

  /** 提醒里字段写成人话（PR #19 产品审查 🟡5）：zh.subject → 中文主题 / Chinese subject……；不认识的原样（不会出现） */
  static final Map<String, List<String>> FIELD_NAMES = Map.of(
      "zh.subject", List.of("中文主题", "Chinese subject"),
      "zh.body", List.of("中文正文", "Chinese body"),
      "en.subject", List.of("英文主题", "English subject"),
      "en.body", List.of("英文正文", "English body"));

  static String fieldName(String field, int lang) {
    List<String> n = FIELD_NAMES.get(field);
    return n == null ? field : n.get(lang);
  }

  /** 提醒里每段改前、改后最多几个字 */
  static final int CHANGE_MAX = 500;
  static final List<String> CUT_NOTE = List.of("（太长，后面省略，全文见审计日志）", " (truncated; see the audit log for the full text)");

  /** 改前改后：转义后超过 CHANGE_MAX 就截短并注明全文在审计日志 */
  static String cut(String s, int lang) {
    if (s == null) return "—";
    String e = SafeText.visible(s).strip();
    if (e.codePointCount(0, e.length()) <= CHANGE_MAX) return e;
    return SafeText.clip(e, CHANGE_MAX) + CUT_NOTE.get(lang);
  }

  private static String v(String s, int max) {
    return s == null ? "—" : SafeText.clip(SafeText.visible(s), max);
  }

  public List<String> securityAlertEmails() {
    return securityAlertEmails;
  }
}
