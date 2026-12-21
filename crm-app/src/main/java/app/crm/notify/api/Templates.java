package app.crm.notify.api;

import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.notify.internal.TemplateRepo;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 通知模板的查看、预览、保存（设置 › 通知模板；说明书 32 的 TZ-3，技术方案 9.2；第 1 批 D3b）。权限 XT-06 由后台的接口层查。
 * <ul>
 *   <li>保存 = 插一个新版本（中文先、英文后，同一个版本号），不改旧行；基于的版本不是当前版本、或插入撞唯一键（别人同时保存）→ 409 TEMPLATE_CHANGED。</li>
 *   <li>保存写一条高危审计（类别"系统"，改前改后只放改了的字段）+ 一封固定正文的安全提醒（{@link TemplateMailer#templateChanged}）。</li>
 *   <li>被拒（400 / 404 / 409）时什么都不写：先查完再写，写到一半撞唯一键就整笔回滚。</li>
 *   <li>预览不写库，用样例值渲染，和真发信同一段代码（{@link TemplateMailer#compose}）。</li>
 * </ul>
 */
@Service
public class Templates {
  public static final String AUDIT_CATEGORY = "系统";
  public static final String AUDIT_ACTION = "改通知模板";
  public static final String OBJECT_TYPE = "template";

  private final TemplateRepo repo;
  private final TemplateMailer mailer;
  private final Audit audit;
  private final Clock clock;

  public Templates(TemplateRepo repo, TemplateMailer mailer, Audit audit, Clock clock) {
    this.repo = repo;
    this.mailer = mailer;
    this.audit = audit;
    this.clock = clock;
  }

  /** 一条客户站内信的中英标题、正文（{@link #renderNotice}） */
  public record Notice(String titleZh, String titleEn, String bodyZh, String bodyEn) {}

  /**
   * 第 6 批 B6-6：只发站内信的模板（不经发件箱，所以不放在 TemplateMailer，M1 的发信入口白名单不变）（收件人 CUSTOMER_NOTICE，如 E-44）用当前版本渲染成站内信——主题当标题、正文当正文，中英分开（站内信按客户语言显示一种），
   * 不加邮件的固定结尾。变量少给一个抛 IllegalStateException（同 {@link TemplateMailer} 发信时）。
   */
  public Notice renderNotice(TemplateKey key, MailVars vars) {
    if (!"CUSTOMER_NOTICE".equals(key.recipients())) throw new IllegalArgumentException(key + " 不是站内信模板");
    for (String n : key.vars()) if (!vars.names().contains(n)) throw new IllegalStateException(key + " 少了变量 " + n);
    Map<String, TemplateRepo.Row> cur = repo.current(key.name());
    TemplateRepo.Row zh = cur.get("zh");
    TemplateRepo.Row en = cur.get("en");
    if (zh == null || en == null) throw new IllegalStateException("通知模板 " + key + " 缺中文或英文");
    java.util.function.BiFunction<String, String, String> r = (text, lang) -> TemplateText.render(text, n -> key.vars().contains(n) ? vars.get(n, lang) : null);
    return new Notice(r.apply(zh.subject(), "zh"), r.apply(en.subject(), "en"), r.apply(zh.body(), "zh"), r.apply(en.body(), "en"));
  }

  /** 谁在改（员工号、姓名、IP） */
  public record Editor(long staffId, String name, String ip) {}

  private static TemplateKey key(String name) {
    TemplateKey k = TemplateKey.of(name);
    if (k == null) throw new BizException(404, "NOT_FOUND", "没有这个通知模板");
    return k;
  }

  private static Map<String, Object> meta(TemplateKey k) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("key", k.name());
    m.put("nameZh", k.nameZh);
    m.put("nameEn", k.nameEn);
    m.put("audience", k.audience.name());
    // 真实收件人（D4-3）：提醒邮箱的两个模板不全是发给安全提醒邮箱的，页面"发给谁"按这个写
    m.put("recipients", k.recipients());
    // 发给安全提醒邮箱的不能改（运维安全审查 🟡2）：列表、详情显示只读，保存回 403 TEMPLATE_LOCKED
    m.put("editable", k.editable());
    return m;
  }

  private static void who(Map<String, Object> m, TemplateRepo.Row r) {
    m.put("version", r.version());
    m.put("changed", r.version() > 1);
    // 服务器时间（TZ-4，和审计页同一种写法 yyyy-MM-dd HH:mm:ss；PR #19 产品审查 🟡6：原来直接给 UTC）
    m.put("updatedAt", r.at() == null ? null : Notices.wall(r.at()));
    m.put("updatedBy", "STAFF".equals(r.byType()) ? r.byName() : null);
  }

  /** 模板列表（固定 10 个，不分页）：键、名字、收件人、当前版本、中英主题、改过没有、最后谁改的 */
  public List<Map<String, Object>> list() {
    Map<String, Map<String, TemplateRepo.Row>> byKey = new LinkedHashMap<>();
    for (TemplateRepo.Row r : repo.allCurrent()) byKey.computeIfAbsent(r.key(), x -> new LinkedHashMap<>()).put(r.lang(), r);
    List<Map<String, Object>> out = new ArrayList<>();
    for (TemplateKey k : TemplateKey.values()) {
      Map<String, TemplateRepo.Row> cur = byKey.getOrDefault(k.name(), Map.of());
      Map<String, Object> m = meta(k);
      TemplateRepo.Row zh = cur.get("zh");
      TemplateRepo.Row en = cur.get("en");
      if (zh != null) who(m, zh);
      m.put("zhSubject", zh == null ? null : zh.subject());
      m.put("enSubject", en == null ? null : en.subject());
      out.add(m);
    }
    return out;
  }

  /** 一个模板的详情：中英主题正文、版本、必须 / 可选变量、样例值 */
  public Map<String, Object> detail(String name) {
    TemplateKey k = key(name);
    Map<String, TemplateRepo.Row> cur = repo.current(k.name());
    TemplateRepo.Row zh = cur.get("zh");
    TemplateRepo.Row en = cur.get("en");
    if (zh == null || en == null) throw new IllegalStateException("通知模板 " + k + " 缺中文或英文");
    Map<String, Object> m = meta(k);
    who(m, zh);
    m.put("zh", Map.of("subject", zh.subject(), "body", zh.body()));
    m.put("en", Map.of("subject", en.subject(), "body", en.body()));
    m.put("required", k.required);
    m.put("optional", k.optional);
    Map<String, Object> samples = new LinkedHashMap<>();
    for (String v : k.vars()) samples.put(v, TemplateKey.SAMPLE.get(v));
    m.put("samples", samples);
    // 正文后面固定加的一句（改不掉，编辑页灰着显示）；没有是 null
    Map<String, Object> tail = new LinkedHashMap<>();
    tail.put("zh", k.fixedTail("zh"));
    tail.put("en", k.fixedTail("en"));
    m.put("fixedTail", tail);
    m.put("subjectMax", TemplateText.SUBJECT_MAX);
    m.put("bodyMax", TemplateText.BODY_MAX);
    return m;
  }

  private static void validate(TemplateKey k, TemplateText.Draft zh, TemplateText.Draft en) {
    Map<String, TemplateText.Problem> p = TemplateText.check(k, zh, en);
    if (p.isEmpty()) return;
    Map<String, Object> fields = new LinkedHashMap<>();
    p.forEach((f, x) -> fields.put(f, x.json()));
    throw new BizException(400, "TEMPLATE_INVALID", "模板有问题，按字段看", Map.of("fields", fields));
  }

  /** 预览（不写库）：先按保存的规则查，有问题 400 TEMPLATE_INVALID（带 fields）；没问题返回用样例值渲染的整封信和中英两份 */
  public Map<String, Object> preview(String name, TemplateText.Draft zh, TemplateText.Draft en) {
    TemplateKey k = key(name);
    validate(k, zh, en);
    MailVars sample = MailVars.sample(k);
    TemplateMailer.Rendered all = TemplateMailer.compose(k, zh.subject(), zh.body(), en.subject(), en.body(), sample);
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("subject", all.subject());
    m.put("body", all.body());
    m.put("zh", part(k, zh, sample, "zh"));
    m.put("en", part(k, en, sample, "en"));
    // 固定结尾在整封信 body 里的位置 [开始, 结束)（按 UTF-16 下标，和浏览器的字符串下标一致）：中文那段的末尾、整封信的末尾。
    // 页面按位置灰显，管理员自己写了同一句话也不会被灰掉（PR #19 第 3 轮复审 🟢7）
    List<int[]> at = new ArrayList<>();
    String zt = k.fixedTail("zh");
    String et = k.fixedTail("en");
    if (zt != null && et != null) {
      int zl = TemplateMailer.section(k, zh.body(), sample, "zh").length();
      at.add(new int[] {zl - zt.length(), zl});
      at.add(new int[] {all.body().length() - et.length(), all.body().length()});
    }
    m.put("tailAt", at);
    return m;
  }

  /** 预览里一种语言：subject、body（可改的部分渲染后）、tail（固定结尾，没有是 null；整封信 body 里就是 withTail 拼上的这一句） */
  private static Map<String, Object> part(TemplateKey k, TemplateText.Draft d, MailVars sample, String lang) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("subject", TemplateText.render(d.subject(), n -> sample.get(n, lang)));
    m.put("body", TemplateText.render(d.body(), n -> sample.get(n, lang)));
    m.put("tail", k.fixedTail(lang));
    return m;
  }

  /** 能不能改：没有这个模板 404；发给安全提醒邮箱的 403 TEMPLATE_LOCKED（接口层在查原因之前先调，save 里再查一遍） */
  public void checkEditable(String name) {
    TemplateKey k = key(name);
    if (!k.editable()) throw new BizException(403, "TEMPLATE_LOCKED", "这个模板只读，不能改（安全相关的文字固定在代码里）");
  }

  /** 保存：返回新版本号。reason 已由接口层查过（必填、长度、字符） */
  @Transactional
  public int save(Editor ed, String name, TemplateText.Draft zh, TemplateText.Draft en, Integer baseVersion, String reason) {
    checkEditable(name);
    TemplateKey k = key(name);
    if (baseVersion == null) throw new BizException(400, "BAD_REQUEST", "缺 baseVersion（基于第几版改的）");
    validate(k, zh, en);
    Map<String, TemplateRepo.Row> cur = repo.current(k.name());
    TemplateRepo.Row oz = cur.get("zh");
    TemplateRepo.Row oe = cur.get("en");
    if (oz == null || oe == null) throw new IllegalStateException("通知模板 " + k + " 缺中文或英文");
    if (oz.version() != baseVersion) throw changed(oz.version());
    List<TemplateMailer.Change> changes = new ArrayList<>();
    Map<String, Object> before = new LinkedHashMap<>();
    Map<String, Object> after = new LinkedHashMap<>();
    diff("zhSubject", "zh.subject", oz.subject(), zh.subject(), before, after, changes);
    diff("zhBody", "zh.body", oz.body(), zh.body(), before, after, changes);
    diff("enSubject", "en.subject", oe.subject(), en.subject(), before, after, changes);
    diff("enBody", "en.body", oe.body(), en.body(), before, after, changes);
    if (changes.isEmpty()) throw new BizException(400, "NO_CHANGE", "模板没有改动");
    int v = oz.version() + 1;
    var now = ClockConfig.utc(clock);
    // 锁顺序（项目地图第 24 条末尾）：只插入，按（模板键, 语言）中文在前、英文在后；撞唯一键 = 别人刚保存了同一版
    if (!repo.insert(k.name(), "zh", v, zh.subject(), zh.body(), ed.staffId(), now)) throw changed(v);
    if (!repo.insert(k.name(), "en", v, en.subject(), en.body(), ed.staffId(), now)) throw changed(v);
    before.put("version", oz.version());
    after.put("version", v);
    audit.write(new Audit.Entry(Audit.Actor.staff(ed.staffId(), ed.name()), AUDIT_CATEGORY, OBJECT_TYPE, k.name(), AUDIT_ACTION, before, after, null, ed.ip(),
        reason.strip(), true));
    mailer.templateChanged(ed.name(), k, v, reason.strip(), changes);
    return v;
  }

  private static BizException changed(int now) {
    return new BizException(409, "TEMPLATE_CHANGED", "别人刚改过这个模板，请重新载入再改", Map.of("version", now));
  }

  private static void diff(String auditKey, String field, String old, String neu, Map<String, Object> before, Map<String, Object> after,
      List<TemplateMailer.Change> changes) {
    if (Objects.equals(old, neu)) return;
    before.put(auditKey, old);
    after.put(auditKey, neu);
    changes.add(new TemplateMailer.Change(field, old, neu));
  }
}
