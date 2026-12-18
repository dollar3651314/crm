package app.crm.notify.internal;

import app.crm.common.time.ClockConfig;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import app.crm.notify.api.TemplateText;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 启动时查通知模板（PR #19 运维安全审查 🟢2、测试审查 🟡3 的"库里的检查"）：Flyway 跑完后，目录里每个模板键当前版本的中文、英文两行都在，
 * 并且都过保存时同一个检查（{@link TemplateText#check}）。管的是"不经过保存接口写进表里的"：迁移脚本（M3 只看得见迁移文件）、有人直接改库。
 *
 * <p>分两种（PR #19 复审 🟡3，Amos 2026-12-11 按默认）：
 * <ul>
 *   <li><b>会让发信失败的</b>（{@link #FATAL}：缺行、变量写法不对、不认识的变量、少了必须的变量）→ 拒绝启动，说清哪个键、哪种语言、哪个字段——
 *       不然要到发信那一刻才抛错，重置 2FA、邀请员工这些业务整笔 500。</li>
 *   <li><b>不影响发信的</b>（网址、展开后太长、看不见的字、空、太长……）→ 记 WARN，给 SECURITY_ALERT_EMAILS 发一封固定正文的提醒
 *       （{@link TemplateMailer#templateCheckWarning}），照常启动。展开后太长的主题由 MailOutbox 截到列宽，不会写库失败。</li>
 * </ul>
 * 每次启动都会再查；提醒 24 小时内最多发一次（复审 🟢4，按发件箱里最近一封 TEMPLATE_CHECK 的时间），直到有人在后台把模板改好保存。恢复办法写在项目地图第 29 条。
 */
@Component
class TemplateStartupCheck implements SmartInitializingSingleton {
  private static final Logger log = LoggerFactory.getLogger(TemplateStartupCheck.class);
  /** 会让发信失败的问题代码（另加"缺行"）；别的代码都只告警 */
  static final Set<String> FATAL = Set.of("VAR_SYNTAX", "UNKNOWN_VAR", "MISSING_VAR");
  static final String MISSING_ROW = "MISSING_ROW";

  private final TemplateRepo repo;
  private final TemplateMailer mailer;
  private final JdbcTemplate jdbc;
  private final Clock clock;

  TemplateStartupCheck(TemplateRepo repo, TemplateMailer mailer, JdbcTemplate jdbc, Clock clock) {
    this.repo = repo;
    this.mailer = mailer;
    this.jdbc = jdbc;
    this.clock = clock;
  }

  /** 24 小时内发过"模板有问题"的提醒就不再发（PR #19 第 4 轮复审 🟢4：容器反复重启时不连发很多封）；只记日志 */
  boolean alertedRecently() {
    Long n = jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind = ? AND created_at >= ?", Long.class,
        TemplateMailer.TEMPLATE_CHECK_KIND, ClockConfig.utc(clock).minusHours(24));
    return n != null && n > 0;
  }

  /** 一处问题：键、字段（缺行时是 zh / en）、代码、细节（可能是库里的原文，只写日志、不进提醒信） */
  record Finding(TemplateKey key, String field, String code, String detail) {
    boolean fatal() {
      return MISSING_ROW.equals(code) || FATAL.contains(code);
    }

    /** 日志、异常里的写法（带细节） */
    String full() {
      if (MISSING_ROW.equals(code)) return key + " 当前版本缺" + ("zh".equals(field) ? "中文" : "英文");
      return key + "/" + field + "：" + code + (detail == null ? "" : " " + detail);
    }

    /** 提醒信里的写法（不带细节） */
    String brief() {
      return key + " / " + field + "：" + code;
    }
  }

  @Override
  public void afterSingletonsInstantiated() {
    List<Finding> all = findings(repo.allCurrent());
    List<String> fatal = all.stream().filter(Finding::fatal).map(Finding::full).toList();
    if (!fatal.isEmpty()) {
      throw new IllegalStateException("通知模板缺行或变量写错，发信会失败，拒绝启动（修好库里的模板再启动，见项目地图第 29 条）：" + String.join("；", fatal));
    }
    List<Finding> warn = all.stream().filter(f -> !f.fatal()).toList();
    if (warn.isEmpty()) return;
    log.warn("通知模板有不影响发信的问题，照常启动，已给安全提醒邮箱发提醒（见项目地图第 29 条）：{}", String.join("；", warn.stream().map(Finding::full).toList()));
    if (alertedRecently()) {
      log.warn("24 小时内已经发过通知模板有问题的提醒，这次不再发");
      return;
    }
    mailer.templateCheckWarning(warn.stream().map(Finding::brief).toList());
  }

  /** 当前版本的行（每个键最大版本号的那几行，allCurrent；只有中文行的那一版算缺英文）里的问题；空 = 没问题 */
  static List<Finding> findings(List<TemplateRepo.Row> current) {
    Map<String, Map<String, TemplateRepo.Row>> byKey = new LinkedHashMap<>();
    for (TemplateRepo.Row r : current) byKey.computeIfAbsent(r.key(), k -> new LinkedHashMap<>()).put(r.lang(), r);
    List<Finding> out = new ArrayList<>();
    for (TemplateKey k : TemplateKey.values()) {
      Map<String, TemplateRepo.Row> m = byKey.getOrDefault(k.name(), Map.of());
      TemplateRepo.Row zh = m.get("zh");
      TemplateRepo.Row en = m.get("en");
      if (zh == null || en == null) {
        if (zh == null) out.add(new Finding(k, "zh", MISSING_ROW, null));
        if (en == null) out.add(new Finding(k, "en", MISSING_ROW, null));
        continue;
      }
      // 会让发信失败的先单独查：TemplateText.check 每个字段只报第一个问题（看不见的字、太长排在变量前面），
      // 不能让一个"只告警"的问题把同一个字段里的变量错误盖住
      List<Finding> fatal = new ArrayList<>();
      fatal.addAll(varProblems(k, "zh", zh));
      fatal.addAll(varProblems(k, "en", en));
      out.addAll(fatal);
      TemplateText.check(k, new TemplateText.Draft(zh.subject(), zh.body()), new TemplateText.Draft(en.subject(), en.body())).forEach((f, pr) -> {
        if (!FATAL.contains(pr.code())) out.add(new Finding(k, f, pr.code(), pr.detail()));
        else if (fatal.stream().noneMatch(x -> x.field().equals(f))) out.add(new Finding(k, f, pr.code(), pr.detail()));
      });
    }
    return out;
  }

  /** 一种语言的变量问题：写法不对（VAR_SYNTAX）、不认识的变量（UNKNOWN_VAR）、少了必须的变量（MISSING_VAR，记在正文上）；不管别的问题 */
  static List<Finding> varProblems(TemplateKey k, String lang, TemplateRepo.Row row) {
    List<Finding> out = new ArrayList<>();
    java.util.Set<String> used = new java.util.HashSet<>();
    boolean syntaxOk = true;
    for (String part : List.of("subject", "body")) {
      String text = "subject".equals(part) ? row.subject() : row.body();
      String field = lang + "." + part;
      java.util.Set<String> vs;
      try {
        vs = TemplateText.vars(text == null ? "" : text);
      } catch (RuntimeException e) {
        out.add(new Finding(k, field, "VAR_SYNTAX", e.getMessage()));
        syntaxOk = false;
        continue;
      }
      vs.stream().filter(v -> !k.vars().contains(v)).findFirst().ifPresent(v -> out.add(new Finding(k, field, "UNKNOWN_VAR", v)));
      used.addAll(vs);
    }
    if (syntaxOk) {
      for (String r : k.required) {
        if (!used.contains(r)) {
          out.add(new Finding(k, lang + ".body", "MISSING_VAR", r));
          break;
        }
      }
    }
    return out;
  }

  /** 问题的文字（测试、排查用） */
  static List<String> problems(List<TemplateRepo.Row> current) {
    return findings(current).stream().map(Finding::full).toList();
  }
}
