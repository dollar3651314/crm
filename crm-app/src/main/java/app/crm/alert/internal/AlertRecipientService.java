package app.crm.alert.internal;

import app.crm.admin.api.AdminContext;
import app.crm.alert.api.AlertCategory;
import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 设置 › 提醒邮箱（D4-c；需求 08 的 R-08-12、AC-08-56；技术方案 09 的 9.1、9.3）。
 *
 * <p>规则：每类至少 1 个（删最后一个回 409）；邮箱格式不对当场 400；新加的先发一封测试邮件，
 * 状态按发件箱那封信的最终结果（PENDING 发送中 / SENT 已发 / FAILED 发送失败），发不出去邮箱照样保存；
 * 每次改动记高危审计，并发“提醒收件人被改”安全提醒给 {@code SECURITY_ALERT_EMAILS} 和改之前的收件人。
 * 并发删同一类的最后一个：先 {@code SELECT … FOR UPDATE} 锁这一类，再数、再删，两个请求排队，只有一个成功。
 * 被拒绝的请求在写任何东西之前就返回（校验全在事务外）。
 */
@Service
public class AlertRecipientService {
  static final String CATEGORY = "系统";
  static final String OBJECT = "alert_recipient";
  private static final int EMAIL_MAX = 254;

  private final AlertRecipientRepo repo;
  private final TemplateMailer mailer;
  private final Audit audit;
  private final Clock clock;
  private final TransactionTemplate tx;

  public AlertRecipientService(AlertRecipientRepo repo, TemplateMailer mailer, Audit audit, Clock clock, PlatformTransactionManager txm) {
    this.repo = repo;
    this.mailer = mailer;
    this.audit = audit;
    this.clock = clock;
    this.tx = new TransactionTemplate(txm);
  }

  /** 页面结构：6 类固定顺序，每类带邮箱和测试邮件状态；另附安全类收件人（只读，来自环境变量） */
  public Map<String, Object> view() {
    Map<String, List<Map<String, Object>>> byCat = new LinkedHashMap<>();
    for (AlertCategory c : AlertCategory.values()) byCat.put(c.name(), new ArrayList<>());
    for (AlertRecipientRepo.Row r : repo.list()) {
      List<Map<String, Object>> l = byCat.get(r.category());
      if (l == null) continue;
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("id", r.id());
      m.put("email", r.email());
      m.put("testStatus", status(r.mailStatus()));
      l.add(m);
    }
    List<Map<String, Object>> cats = new ArrayList<>();
    for (AlertCategory c : AlertCategory.values()) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("key", c.name());
      m.put("nameZh", c.nameZh());
      m.put("nameEn", c.nameEn());
      m.put("emails", byCat.get(c.name()));
      cats.add(m);
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("categories", cats);
    out.put("securityEmails", mailer.securityAlertEmails());
    return out;
  }

  /** 没有填任何邮箱的类别（首页待办第 3 个来源用） */
  public List<AlertCategory> emptyCategories() {
    List<String> filled = repo.list().stream().map(AlertRecipientRepo.Row::category).distinct().toList();
    List<AlertCategory> out = new ArrayList<>();
    for (AlertCategory c : AlertCategory.values()) if (!filled.contains(c.name())) out.add(c);
    return out;
  }

  public Map<String, Object> add(String categoryCode, String rawEmail, AdminContext ctx, String ip) {
    AlertCategory category = AlertCategory.of(categoryCode).orElseThrow(() -> new BizException(400, "CATEGORY_INVALID", "类别不对"));
    String email = email(rawEmail);
    List<String> before = repo.emailsOf(category.name());
    if (before.contains(email)) throw new BizException(409, "DUPLICATE", "这个邮箱已经在这一类里了");
    LocalDateTime now = ClockConfig.utc(clock);
    long id = tx.execute(st -> {
      long newId = repo.insert(category.name(), email, ctx.staffId(), now);
      long mailId = sendTest(category, email);
      repo.setTestMail(newId, mailId);
      audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), CATEGORY, OBJECT, String.valueOf(newId), "添加提醒邮箱",
          null, Map.of("category", category.name(), "email", email), null, ip, null, true));
      return newId;
    });
    alertChanged(ctx, "添加", category, email, before);
    AlertRecipientRepo.Row row = repo.byId(id);
    return Map.of("id", id, "testStatus", status(row == null ? null : row.mailStatus()));
  }

  public void delete(long id, AdminContext ctx, String ip) {
    String[] info = tx.execute(st -> {
      AlertRecipientRepo.Row row = repo.byId(id);
      if (row == null) throw new BizException(404, "NOT_FOUND", "这个邮箱已经被删了");
      // 锁住这一类再数：两个并发删同一个“最后一个”时排队，后到的会看到 1 个，回 409
      List<Long> ids = repo.lockCategory(row.category());
      // 用锁定读的结果判断,不能再用 COUNT(*):普通 SELECT 走事务快照,两个并发请求都看到 2 行会都放行
      if (!ids.contains(id)) throw new BizException(404, "NOT_FOUND", "这条已经被删了");
      if (ids.size() <= 1) throw new BizException(409, "LAST_ONE", "每类至少留 1 个");
      List<String> before = repo.emailsOf(row.category());
      repo.delete(id);
      audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), CATEGORY, OBJECT, String.valueOf(id), "删除提醒邮箱",
          Map.of("category", row.category(), "email", row.email()), null, Map.of("left", ids.size() - 1), ip, null, true));
      return new String[] { row.category(), row.email(), String.join("\u0000", before) };
    });
    AlertCategory cat = AlertCategory.of(info[0]).orElse(null);
    if (cat != null) alertChanged(ctx, "删除", cat, info[1], List.of(info[2].split("\u0000")));
  }

  public Map<String, Object> retry(long id, AdminContext ctx, String ip) {
    AlertRecipientRepo.Row row = repo.byId(id);
    if (row == null) throw new BizException(404, "NOT_FOUND", "这个邮箱已经被删了");
    AlertCategory cat = AlertCategory.of(row.category()).orElseThrow(() -> new BizException(400, "CATEGORY_INVALID", "类别不对"));
    long mailId = sendTest(cat, row.email());
    repo.setTestMail(id, mailId);
    audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), CATEGORY, OBJECT, String.valueOf(id), "重发测试邮件", null, null,
        Map.of("category", cat.name(), "email", row.email()), ip, null, false));
    AlertRecipientRepo.Row after = repo.byId(id);
    return Map.of("testStatus", status(after == null ? null : after.mailStatus()));
  }

  /** 发一封测试邮件，返回发件箱那封信的 id（状态后面按这个 id 查） */
  private long sendTest(AlertCategory category, String email) {
    return mailer.sendToId(TemplateKey.ALERT_TEST, email, MailVars.of().put("category", category.nameZh()));
  }

  /** 改动之后发安全提醒：环境变量里的收件人 + 这一类改之前的收件人（去重由 sendTo 做） */
  private void alertChanged(AdminContext ctx, String action, AlertCategory category, String email, List<String> before) {
    List<String> to = new ArrayList<>(mailer.securityAlertEmails());
    to.addAll(before);
    to.add(email);
    mailer.sendTo(TemplateKey.ALERT_CHANGED, to, MailVars.of().put("operator", ctx.name()).put("action", action)
        .put("category", category.nameZh()).put("email", email));
  }

  static String status(String mailStatus) {
    if (mailStatus == null) return "NONE";
    return switch (mailStatus) {
      case "SENT" -> "SENT";
      case "FAILED" -> "FAILED";
      default -> "PENDING";
    };
  }

  /** 邮箱：去掉首尾空格；长度和列一致（254）；格式不对当场 400 */
  static String email(String raw) {
    String e = raw == null ? "" : raw.strip();
    if (e.isEmpty()) throw new BizException(400, "EMAIL_INVALID", "请填邮箱");
    if (e.length() > EMAIL_MAX) throw new BizException(400, "EMAIL_INVALID", "邮箱最多 254 个字符");
    if (!e.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")) throw new BizException(400, "EMAIL_INVALID", "邮箱格式不对");
    return e;
  }
}
