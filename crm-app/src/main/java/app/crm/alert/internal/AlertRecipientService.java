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
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 设置 › 提醒邮箱（第 1 批 D4-c；需求 08 的 R-08-12、AC-08-56，32 的 E-32；技术方案 09 的 9.3、04 的 4.9）。
 *
 * <ul>
 *   <li>邮箱去掉首尾空格、转小写后入库（A@x 和 a@x 算同一个；🟡1）；规则同员工邮箱（可见 ASCII）；最多 {@link #EMAIL_MAX} 个字（和列长一致），格式不对当场 400；同一类重复 409。</li>
 *   <li>新加的发一封测试邮件"已加入 crm 提醒"（ALERT_TEST），状态取发件箱那封信的最终结果：PENDING 发送中 / SENT 已发 / FAILED 发送失败；
 *       发不出去邮箱照样保存，FAILED 的可以重发。</li>
 *   <li>每类至少 1 个：删最后一个 409 LAST_ONE。删之前锁住这一类的全部行再数（锁定读，不用 COUNT(*)），两个并发删同一类最后两个只有一个成功。</li>
 *   <li>添加也先锁住这一类（PR #26 联合审查 🟡4），"改之前的收件人"取锁到的；两个人同时往同一类加，后到的排在先到的后面，安全提醒的收件人含先到的那个。</li>
 *   <li>添加、删除都在<b>同一个事务</b>里：写表、高危审计、安全提醒"提醒收件人被改"（ALERT_CHANGED，发给 SECURITY_ALERT_EMAILS 和这一类改之前的收件人）
 *       一起提交或一起回滚（发件箱本来就是在当前事务里排信）。被拒的请求（400 / 403 / 404 / 409）在事务里抛出，什么都不留。</li>
 * </ul>
 * 事务里不调 REQUIRES_NEW（项目地图第 4 节第 33 条）；只锁 alert_recipient 一张表（全局锁顺序的"提醒邮箱"层，第 34 条）。
 */
@Service
public class AlertRecipientService implements app.crm.alert.api.AlertRecipients {
  static final String AUDIT_CATEGORY = "系统";
  static final String OBJECT = "alert_recipient";
  static final String ACT_ADD = "添加提醒邮箱";
  static final String ACT_DELETE = "删除提醒邮箱";
  static final String ACT_RETRY = "重发测试邮件";
  /** 邮箱最多几个字（RFC 5321 的地址上限），和 V10 的 email VARCHAR(254) 一致 */
  public static final int EMAIL_MAX = 254;
  /** 和员工邮箱同一条规则（StaffService.EMAIL）：可见 ASCII、本地部分最多 64 个、域名带点；不许空格、控制字符、全角字 */
  static final Pattern EMAIL = Pattern.compile("[!-?A-~]{1,64}@[!-?A-~]+\\.[!-?A-~]+");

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

  /** 页面：6 类固定顺序，每类带邮箱和测试邮件状态；另附安全类收件人（只读，来自环境变量 SECURITY_ALERT_EMAILS） */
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
    out.put("emailMax", EMAIL_MAX);
    return out;
  }

  /** 一个邮箱都没填的类别（首页待办第 3 个来源；和页面同一份数据） */
  @Override
  public List<String> emailsOf(AlertCategory category) {
    return repo.emailsOf(category.name());
  }

  public List<AlertCategory> emptyCategories() {
    List<String> filled = repo.filledCategories();
    List<AlertCategory> out = new ArrayList<>();
    for (AlertCategory c : AlertCategory.values()) if (!filled.contains(c.name())) out.add(c);
    return out;
  }

  /** 添加：返回新行的 id 和测试邮件状态（刚排进发件箱，是 PENDING） */
  public Map<String, Object> add(String categoryCode, String rawEmail, AdminContext ctx, String ip) {
    AlertCategory category = category(categoryCode);
    String email = email(rawEmail);
    LocalDateTime now = ClockConfig.utc(clock);
    long id = withDeadlockRetry(() -> tx.execute(st -> {
      // 先锁住这一类（PR #26 联合审查 🟡4）：两个人同时往同一类加，后到的等先到的提交，"改之前的收件人"读到的是先到的加完以后的
      List<String> before = repo.lockCategory(category.name()).stream().map(AlertRecipientRepo.Locked::email).toList();
      if (before.contains(email)) throw duplicate();
      // 同一个邮箱被别人刚插进来（还没提交时就锁不到它）：撞唯一键，按"已经在这一类里了"回 409
      long newId = repo.insert(category.name(), email, ctx.staffId(), now);
      if (newId < 0) throw duplicate();
      long mailId = mailer.sendTracked(TemplateKey.ALERT_TEST, email, MailVars.of().put("category", category.nameZh(), category.nameEn()));
      repo.setTestMail(newId, mailId);
      Map<String, Object> after = new LinkedHashMap<>();
      after.put("category", category.name());
      after.put("email", email);
      audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), AUDIT_CATEGORY, OBJECT, String.valueOf(newId), ACT_ADD, null, after,
          Map.of("total", before.size() + 1), ip, null, true));
      alertChanged(ctx, true, category, email, before);
      return newId;
    }));
    AlertRecipientRepo.Row row = repo.byId(id);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("id", id);
    out.put("testStatus", status(row == null ? null : row.mailStatus()));
    return out;
  }

  public void delete(long id, AdminContext ctx, String ip) {
    // 死锁也整个事务重来（#223 审查 🟡3，crm-lock-index-check#1）：锁这一类已钉死索引、正常只排队；万一还是死锁（例如和添加撞间隙锁），
    // 被回滚的那个重来时先到的已提交，后到的照规则看到只剩 1 个回 LAST_ONE，而不是 409 STATE_CHANGED
    withDeadlockRetry(() -> tx.execute(st -> {
      AlertRecipientRepo.Row row = repo.byId(id);
      if (row == null) throw notFound();
      AlertCategory category = category(row.category());
      // 锁住这一类再数：两个并发删同一类的最后两个时排队，后到的看到锁住时只剩 1 个，回 409
      List<AlertRecipientRepo.Locked> locked = repo.lockCategory(row.category());
      if (locked.stream().noneMatch(l -> l.id() == id)) throw notFound();
      if (locked.size() <= 1) throw new BizException(409, "LAST_ONE", "每类至少留 1 个邮箱");
      List<String> before = locked.stream().map(AlertRecipientRepo.Locked::email).toList();
      repo.delete(id);
      Map<String, Object> was = new LinkedHashMap<>();
      was.put("category", category.name());
      was.put("email", row.email());
      audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), AUDIT_CATEGORY, OBJECT, String.valueOf(id), ACT_DELETE, was, null,
          Map.of("total", before.size() - 1), ip, null, true));
      alertChanged(ctx, false, category, row.email(), before);
      return null;
    }));
  }

  /** 重发测试邮件：只有上一封"发送失败"的能重发（发送中的再发会重复），返回新的测试邮件状态 */
  public Map<String, Object> retry(long id, AdminContext ctx, String ip) {
    tx.executeWithoutResult(st -> {
      AlertRecipientRepo.Row row = repo.lockOne(id);
      if (row == null) throw notFound();
      if (!"FAILED".equals(status(row.mailStatus()))) throw new BizException(409, "NOT_FAILED", "测试邮件没有发送失败，不用重发");
      AlertCategory category = category(row.category());
      long mailId = mailer.sendTracked(TemplateKey.ALERT_TEST, row.email(), MailVars.of().put("category", category.nameZh(), category.nameEn()));
      repo.setTestMail(id, mailId);
      Map<String, Object> extra = new LinkedHashMap<>();
      extra.put("category", category.name());
      extra.put("email", row.email());
      audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), AUDIT_CATEGORY, OBJECT, String.valueOf(id), ACT_RETRY, null, null, extra, ip,
          null, false));
    });
    AlertRecipientRepo.Row after = repo.byId(id);
    return Map.of("testStatus", status(after == null ? null : after.mailStatus()));
  }

  /** 添加、删除最多试几次（遇到死锁整个事务重来） */
  static final int ADD_TRIES = 3;

  /**
   * 遇到死锁整个事务重来（最多 {@link #ADD_TRIES} 次）。为什么会死锁：这一类还没有邮箱时，锁这一类只能锁住"这一段空位"（间隙锁），
   * 两个人的间隙锁不互斥、都锁到了，再各自插入时互相等对方的间隙锁，MySQL 判一方死锁、回滚它整个事务。重来时先到的已经提交，
   * 后到的锁这一类就会看到它（改之前的收件人含先到的那个；同一个邮箱就 409 DUPLICATE）。死锁时事务已整个回滚，表、审计、发件箱都没留，可以安全重来。
   * 试满了照常抛出（统一错误处理回 409 STATE_CHANGED，请刷新再试）。
   */
  static <T> T withDeadlockRetry(java.util.function.Supplier<T> work) {
    for (int i = 1; ; i++) {
      try {
        return work.get();
      } catch (org.springframework.dao.PessimisticLockingFailureException e) {
        if (i >= ADD_TRIES || AlertRecipientRepo.mysqlError(e) != AlertRecipientRepo.DEADLOCK) throw e;
      }
    }
  }

  /** 安全提醒"提醒收件人被改"：SECURITY_ALERT_EMAILS + 这一类改之前的收件人（删除时含被删的那个；添加时不含新加的，新加的收到的是测试邮件） */
  private void alertChanged(AdminContext ctx, boolean added, AlertCategory category, String email, List<String> before) {
    mailer.alertAlso(TemplateKey.ALERT_CHANGED, before, MailVars.of().put("operator", ctx.name()).put("action", added ? "添加" : "删除", added ? "added" : "removed")
        .put("category", category.nameZh(), category.nameEn()).put("email", email));
  }

  /** 发件箱状态 → 页面上的测试邮件状态：没发过 NONE；PENDING / SENDING 都算发送中 */
  static String status(String mailStatus) {
    if (mailStatus == null) return "NONE";
    return switch (mailStatus) {
      case "SENT" -> "SENT";
      case "FAILED" -> "FAILED";
      default -> "PENDING";
    };
  }

  static AlertCategory category(String code) {
    return AlertCategory.of(code).orElseThrow(() -> new BizException(400, "CATEGORY_INVALID", "提醒类别不对"));
  }

  /** 邮箱：去掉首尾空格、转小写；空的、超过 254 个字、格式不对 400 EMAIL_INVALID */
  static String email(String raw) {
    String e = raw == null ? "" : raw.strip();
    if (e.isEmpty()) throw new BizException(400, "EMAIL_INVALID", "请填邮箱");
    if (e.length() > EMAIL_MAX) throw new BizException(400, "EMAIL_INVALID", "邮箱最多 " + EMAIL_MAX + " 个字符");
    if (!EMAIL.matcher(e).matches()) throw new BizException(400, "EMAIL_INVALID", "邮箱格式不对，例：name@example.com");
    return e.toLowerCase(Locale.ROOT);
  }

  private static BizException duplicate() {
    return new BizException(409, "DUPLICATE", "这个邮箱已经在这一类里了");
  }

  private static BizException notFound() {
    return new BizException(404, "NOT_FOUND", "这个邮箱已经被删了");
  }
}
