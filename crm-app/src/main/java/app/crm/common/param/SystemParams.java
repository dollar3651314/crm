package app.crm.common.param;

import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.common.guard.ProductionGuard;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 后台"设置 › 系统参数"能改的参数（crm-proto-gap#1 第 4 项；迁移清单 A1～A4 由主会话 12-29 确认）：
 * <ul>
 *   <li>A1 不接受的国家 / 地区（注册、KYC 提交共用，原 {@code CRM_EXCLUDED_COUNTRIES}）；</li>
 *   <li>A2 每个客户最多几个交易账号（原 {@code MtOpenService.ACCOUNT_LIMIT = 5}）；</li>
 *   <li>A3 安全提醒 N13 的单笔大额门槛和审批人当天累计每档（原 {@code LargeAmountAlerts} 的 5,000 / 20,000）；</li>
 *   <li>A4 审批领取多少分钟没处理自动放回（原 {@code CRM_APPROVAL_CLAIM_MINUTES}）；</li>
 *   <li>注册按来源地址每小时 / 每天的上限（crm-a-batch#1#9，#304 审查 🟡1：所有国家都能注册以后，运营商共享地址、推介会会挡到真客户，
 *       要能马上调、不用改 .env 重启；原 {@code CRM_REGISTER_IP_PER_HOUR} / {@code CRM_REGISTER_IP_PER_DAY}）。每小时的不能大于每天的，改哪一个都按另一个现在的值核。</li>
 * </ul>
 *
 * <p><b>后台的值为准</b>：读的时候先看 {@code sys_param} 这一行，有、而且读得懂就用它；没有（或被手工 SQL 写坏）才退回 .env / 代码里的默认值。
 * <b>第一次迁移</b>：启动时（{@code crm.params.import-env}，默认开）对每个还没有行的参数，把当时生效的 .env / 默认值插进去一次，写一条高危审计
 * "导入系统参数"（经办人"系统"，附来源）；已经有行的不动（以后改 .env 不再生效，项目地图写明）。.env 里不接受国家为空（开发环境）时不导入这一项。
 * 测试配置关掉导入（几个测试上下文各自配了不同的领取分钟数，共用一个库时后台为准会互相串），导入本身由 {@code SystemParamsTest} 直接调。
 *
 * <p>改：要原因，按参数做范围校验（账号上限 1～20、金额大于 0、每档整数、国家按 ISO 3166-1 两位，认不出的拒绝），写高危审计"改系统参数"（改前改后）。
 * 读有 1 秒的进程内缓存（审批列表每行都要判领取过期，不每行查一次库）；本实例改了、导入了立刻作废。
 *
 * <p><b>防两个人互相覆盖</b>（crm-sysparam-fix#1，测试经理回归 R4）：页面每行带版本号 {@code version}（0 = 还没有这一行），保存时必须带回；
 * 写用带条件的 UPDATE（版本号还是读到的那个才改），改不到回 409 {@code PARAM_STALE}"已被别人改过，请刷新"。审计的"改前"在事务里直接读库（不走缓存），
 * 版本号对得上才写，所以就是保存那一刻的真实值。
 * <p><b>不接受的国家可以设成空</b>（同一派工第 2 项）：和 .env 的规矩一致——非生产允许空（= 不排除任何国家，要 {@code confirmEmpty} 二次确认、照记高危审计），
 * 生产必须至少 1 个（{@link ProductionGuard} 对 {@code CRM_EXCLUDED_COUNTRIES} 的要求），后台也拒绝空。后台存的空串在非生产读出来就是"不排除"，
 * 在生产按读不懂处理、退回 .env（生产的 .env 一定非空）。
 * <p><b>生产明确"不排除任何国家"</b>（crm-a-batch#1#2，Amos 2026-12-31 定：所有国家都能注册，由审核人员人工过滤）：.env 写
 * {@code CRM_EXCLUDED_COUNTRIES=NONE}（只能单独写，不能和国家混写）= 空名单；生产也允许后台设成空（照样要二次确认、记高危审计）。
 * 真留空（忘了填）照旧由 {@link ProductionGuard} 拒绝启动。
 */
@Component
public class SystemParams {
  private static final Logger log = LoggerFactory.getLogger(SystemParams.class);

  public static final String EXCLUDED_COUNTRIES = "registration.excluded-countries";
  /** .env 里明确写"不排除任何国家"用的值（区别于没填） */
  public static final String COUNTRIES_NONE = "NONE";
  public static final String ACCOUNT_LIMIT = "tradeacct.account-limit";
  public static final String LARGE_AMOUNT = "alert.large-amount";
  public static final String LARGE_TIER = "alert.large-tier";
  public static final String CLAIM_MINUTES = "approval.claim-minutes";
  public static final String REGISTER_IP_PER_HOUR = "registration.ip-per-hour";
  public static final String REGISTER_IP_PER_DAY = "registration.ip-per-day";
  /** 页面上的顺序 */
  public static final List<String> KEYS = List.of(EXCLUDED_COUNTRIES, ACCOUNT_LIMIT, LARGE_AMOUNT, LARGE_TIER, CLAIM_MINUTES, REGISTER_IP_PER_HOUR, REGISTER_IP_PER_DAY);

  public static final int DEFAULT_ACCOUNT_LIMIT = 5;
  public static final BigDecimal DEFAULT_LARGE_AMOUNT = new BigDecimal("5000.00");
  public static final BigDecimal DEFAULT_LARGE_TIER = new BigDecimal("20000");
  public static final int ACCOUNT_LIMIT_MIN = 1;
  public static final int ACCOUNT_LIMIT_MAX = 20;
  public static final int CLAIM_MINUTES_MIN = 1;
  public static final int CLAIM_MINUTES_MAX = 1440;
  /** 注册按地址上限的范围：至少 1（0 = 谁都注册不了，要停注册用应急开关）；上限够推介会、大的共享出口用 */
  public static final int REGISTER_IP_MIN = 1;
  public static final int REGISTER_IP_HOUR_MAX = 10_000;
  public static final int REGISTER_IP_DAY_MAX = 100_000;
  /** 每小时大于每天时 400 PARAM_INVALID 带的 reason（前端按它取文案） */
  public static final String HOUR_OVER_DAY = "HOUR_OVER_DAY";
  /** 金额上限（approval_day_total.total、资金金额列都是 DECIMAL(18,2)） */
  public static final BigDecimal AMOUNT_MAX = app.crm.common.money.Amounts.MAX;
  /** 原因最多几个字（audit_log.reason 是 VARCHAR(500)；控制字符、看不见的字由后台接口的 Reasons 先挡） */
  public static final int REASON_MAX = 500;
  /** ISO 3166-1 两位（JDK 自带的清单） */
  public static final Set<String> ISO_COUNTRIES = Set.copyOf(Arrays.asList(Locale.getISOCountries()));

  static final long CACHE_NANOS = 1_000_000_000L;

  /** 值从哪来：ADMIN = 后台（sys_param 有行）；ENV = .env 变量；DEFAULT = 代码默认 */
  public enum Source { ADMIN, ENV, DEFAULT }

  /** 页面上的一行：键、现在生效的值（规范写法）、来源、最后改的时刻（UTC，没有行为 null）、改的人（系统导入为 null） */
  public record Item(String key, String value, Source source, LocalDateTime updatedAt, Long updatedBy, long version) {}

  /** 不接受的国家设成空时，没带二次确认 / 在生产：400 PARAM_INVALID 带的 reason（前端按它取文案） */
  public static final String EMPTY_NEEDS_CONFIRM = "EMPTY_NEEDS_CONFIRM";
  public static final String EMPTY_IN_PRODUCTION = "EMPTY_IN_PRODUCTION";

  private final SysParams params;
  private final Audit audit;
  private final TransactionTemplate tx;
  private final String envCountries;
  private final int envClaimMinutes;
  private final int envRegisterPerHour;
  private final int envRegisterPerDay;
  private final boolean importEnv;
  /** 不接受的国家能不能是空：非生产 profile 才行（和 ProductionGuard 对 CRM_EXCLUDED_COUNTRIES 的要求一致） */
  private final boolean allowEmptyCountries;
  private volatile Cached cached;

  /**
   * 注册按地址上限的生产默认值（crm-a-batch#1#12，Amos 2026-12-31"按默认"：每小时 30、每天 200；以前 10 / 30）。
   * .env 没写 CRM_REGISTER_IP_PER_HOUR / _PER_DAY 时用它，第一次启动导入后台"设置 › 系统参数"；application.yml、deploy/compose.prod.yml 写同样的数。
   */
  public static final int DEFAULT_REGISTER_PER_HOUR = 30;
  public static final int DEFAULT_REGISTER_PER_DAY = 200;

  private record Cached(long at, Map<String, SysParams.Row> rows) {}

  @Autowired
  public SystemParams(SysParams params, Audit audit, PlatformTransactionManager txm,
      @Value("${crm.registration.excluded-countries:}") String envCountries,
      @Value("${crm.approval.claim-minutes:30}") int envClaimMinutes,
      @Value("${crm.portal.register.ip-per-hour:" + DEFAULT_REGISTER_PER_HOUR + "}") int envRegisterPerHour,
      @Value("${crm.portal.register.ip-per-day:" + DEFAULT_REGISTER_PER_DAY + "}") int envRegisterPerDay,
      @Value("${crm.params.import-env:true}") boolean importEnv, Environment env) {
    this(params, audit, txm, envCountries, envClaimMinutes, envRegisterPerHour, envRegisterPerDay, importEnv,
        env != null && (!ProductionGuard.isProduction(env) || countriesNone(envCountries)));
  }

  /** 同上，注册按地址上限用默认 {@link #DEFAULT_REGISTER_PER_HOUR} / {@link #DEFAULT_REGISTER_PER_DAY}（单元用例用，不经 Spring） */
  public SystemParams(SysParams params, Audit audit, PlatformTransactionManager txm, String envCountries, int envClaimMinutes, boolean importEnv, Environment env) {
    this(params, audit, txm, envCountries, envClaimMinutes, DEFAULT_REGISTER_PER_HOUR, DEFAULT_REGISTER_PER_DAY, importEnv, env);
  }

  /** .env 是不是明确写了 NONE（不排除任何国家；大小写、前后空白不计） */
  public static boolean countriesNone(String spec) {
    return spec != null && spec.strip().equalsIgnoreCase(COUNTRIES_NONE);
  }

  SystemParams(SysParams params, Audit audit, PlatformTransactionManager txm, String envCountries, int envClaimMinutes, boolean importEnv,
      boolean allowEmptyCountries) {
    this(params, audit, txm, envCountries, envClaimMinutes, DEFAULT_REGISTER_PER_HOUR, DEFAULT_REGISTER_PER_DAY, importEnv, allowEmptyCountries);
  }

  SystemParams(SysParams params, Audit audit, PlatformTransactionManager txm, String envCountries, int envClaimMinutes, int envRegisterPerHour,
      int envRegisterPerDay, boolean importEnv, boolean allowEmptyCountries) {
    if (envClaimMinutes < CLAIM_MINUTES_MIN) throw new IllegalStateException("crm.approval.claim-minutes 至少 1 分钟");
    // 注册按地址上限（crm-a-batch#1#9）：.env 的值写错（0、负数、每小时大于每天、超范围）拒绝启动，不悄悄改成别的
    if (envRegisterPerHour < REGISTER_IP_MIN || envRegisterPerHour > REGISTER_IP_HOUR_MAX || envRegisterPerDay < envRegisterPerHour || envRegisterPerDay > REGISTER_IP_DAY_MAX) {
      throw new IllegalStateException("CRM_REGISTER_IP_PER_HOUR 要在 " + REGISTER_IP_MIN + "～" + REGISTER_IP_HOUR_MAX + "、CRM_REGISTER_IP_PER_DAY 要 ≥ 每小时的且 ≤ "
          + REGISTER_IP_DAY_MAX + "（现在 " + envRegisterPerHour + " / " + envRegisterPerDay + "）");
    }
    this.envRegisterPerHour = envRegisterPerHour;
    this.envRegisterPerDay = envRegisterPerDay;
    this.params = params;
    this.audit = audit;
    this.tx = txm == null ? null : new TransactionTemplate(txm);
    this.envCountries = envCountries == null || countriesNone(envCountries) ? "" : envCountries;
    this.envClaimMinutes = envClaimMinutes;
    this.importEnv = importEnv;
    this.allowEmptyCountries = allowEmptyCountries;
  }

  /** 单元测试用：不连库，全部是 .env / 默认值 */
  public static SystemParams fixed(String countries, int claimMinutes) {
    return new SystemParams(null, null, null, countries, claimMinutes, false, true);
  }

  // ---------- 读（后台为准，没有退回 .env / 默认） ----------

  /** 不接受的国家能不能设成空（非生产）；页面按它决定给不给"不排除任何国家" */
  public boolean allowEmptyCountries() {
    return allowEmptyCountries;
  }

  public Set<String> excludedCountries() {
    String v = admin(EXCLUDED_COUNTRIES);
    return v != null ? parseCountries(v) : parseCountries(envCountries);
  }

  public int accountLimit() {
    Integer v = intOrNull(admin(ACCOUNT_LIMIT), ACCOUNT_LIMIT_MIN, ACCOUNT_LIMIT_MAX);
    return v != null ? v : DEFAULT_ACCOUNT_LIMIT;
  }

  public BigDecimal largeAmount() {
    BigDecimal v = moneyOrNull(admin(LARGE_AMOUNT), false);
    return v != null ? v : DEFAULT_LARGE_AMOUNT;
  }

  public BigDecimal largeTier() {
    BigDecimal v = moneyOrNull(admin(LARGE_TIER), true);
    return v != null ? v : DEFAULT_LARGE_TIER;
  }

  public int claimMinutes() {
    Integer v = intOrNull(admin(CLAIM_MINUTES), CLAIM_MINUTES_MIN, CLAIM_MINUTES_MAX);
    return v != null ? v : envClaimMinutes;
  }

  /** 同一来源地址每小时最多注册成功几个（后台为准，没有退回 .env；读 1 秒缓存，后台改了马上生效） */
  public int registerIpPerHour() {
    Integer v = intOrNull(admin(REGISTER_IP_PER_HOUR), REGISTER_IP_MIN, REGISTER_IP_HOUR_MAX);
    return v != null ? v : envRegisterPerHour;
  }

  /** 同一来源地址每天（UTC）最多注册成功几个；不会小于每小时的（手工 SQL 写反了按每小时的算） */
  public int registerIpPerDay() {
    Integer v = intOrNull(admin(REGISTER_IP_PER_DAY), REGISTER_IP_MIN, REGISTER_IP_DAY_MAX);
    return Math.max(v != null ? v : envRegisterPerDay, registerIpPerHour());
  }

  /** 页面上的全部参数（按 {@link #KEYS} 的顺序） */
  public List<Item> list() {
    Map<String, SysParams.Row> rows = rows(true);
    List<Item> out = new ArrayList<>();
    for (String k : KEYS) {
      SysParams.Row r = rows.get(k);
      boolean ok = r != null && valid(k, r.value());
      out.add(new Item(k, current(k), ok ? Source.ADMIN : fallbackSource(k), r == null ? null : r.updatedAt(), r == null ? null : r.updatedBy(),
          r == null ? 0 : r.version()));
    }
    return out;
  }

  // ---------- 改 ----------

  /** 改了之后（值真的变了）在同一事务里要做的事：#225 审查 🟡1，大额门槛、每档、不接受国家改了发安全提醒（发信在 admin.auth，这里不依赖 notify） */
  @FunctionalInterface
  public interface OnChanged {
    void changed(String key, String before, String after, String reason);
  }

  /**
   * 后台改一个参数：校验 → 比对版本号写 → 高危审计（改前改后、原因）。值和现在一样也照写一条（有人有意确认过），返回改后的这一行。
   * 调用方已按 XT-03 鉴权。{@code version} 是页面读到的版本号（0 = 当时还没有这一行），对不上回 409 PARAM_STALE；
   * {@code confirmEmpty}：把不接受的国家设成空（不排除任何国家）时的二次确认。
   */
  public Item update(String key, String raw, String reason, long version, boolean confirmEmpty, long staffId, String staffName, String ip, OnChanged onChanged) {
    if (!KEYS.contains(key)) throw new BizException(404, "PARAM_NOT_FOUND", "没有这个系统参数");
    String why = reason == null ? "" : reason.strip();
    if (why.isEmpty()) throw new BizException(400, "REASON_REQUIRED", "请填写修改原因");
    if (why.length() > REASON_MAX) throw new BizException(400, "REASON_TOO_LONG", "原因最多 " + REASON_MAX + " 个字");
    String value = emptyCountries(key, raw) ? checkEmpty(confirmEmpty) : normalize(key, raw);
    tx.executeWithoutResult(s -> {
      checkHourDay(key, value);
      // 事务里直接读库（不走 1 秒缓存）：版本号对得上才写，读到的就是保存那一刻的真实值，审计的"改前"用它
      SysParams.Row r = params.getAll(List.of(key)).get(key);
      long now = r == null ? 0 : r.version();
      if (now != version) throw stale(key, version, now);
      boolean ok = r != null && valid(key, r.value());
      String before = ok ? normalizeQuiet(key, r.value()) : fallback(key);
      Source from = ok ? Source.ADMIN : fallbackSource(key);
      boolean written = r == null ? params.insertIfAbsent(key, value, staffId) : params.setIfVersion(key, value, staffId, version);
      if (!written) throw stale(key, version, -1);
      invalidate();
      Map<String, Object> b = new LinkedHashMap<>();
      b.put("value", before);
      b.put("source", from.name());
      Map<String, Object> after = new LinkedHashMap<>();
      after.put("value", value);
      if (value.isEmpty()) after.put("meaning", "不排除任何国家");
      audit.write(new Audit.Entry(Audit.Actor.staff(staffId, staffName), "系统", "sys_param", key, "改系统参数", b, after,
          Map.of("reason", why), ip, why, true));
      if (onChanged != null && !value.equals(before)) onChanged.changed(key, before, value, why);
    });
    invalidate();
    return list().stream().filter(i -> i.key().equals(key)).findFirst().orElseThrow();
  }

  /** 每小时的注册上限不能大于每天的：改哪一个都按另一个现在生效的值（直接读库、不走缓存）核 */
  private void checkHourDay(String key, String value) {
    if (!REGISTER_IP_PER_HOUR.equals(key) && !REGISTER_IP_PER_DAY.equals(key)) return;
    invalidate();
    int hour = REGISTER_IP_PER_HOUR.equals(key) ? Integer.parseInt(value) : registerIpPerHour();
    int day = REGISTER_IP_PER_DAY.equals(key) ? Integer.parseInt(value) : registerIpDayRaw();
    if (hour > day) {
      throw invalid(key, "每小时的注册上限（" + hour + "）不能大于每天的（" + day + "）", Map.of("reason", HOUR_OVER_DAY, "hour", hour, "day", day));
    }
  }

  private int registerIpDayRaw() {
    Integer v = intOrNull(admin(REGISTER_IP_PER_DAY), REGISTER_IP_MIN, REGISTER_IP_DAY_MAX);
    return v != null ? v : envRegisterPerDay;
  }

  /** 是不是要把不接受的国家设成空（不排除任何国家） */
  private static boolean emptyCountries(String key, String raw) {
    return EXCLUDED_COUNTRIES.equals(key) && parseCountries(raw).isEmpty();
  }

  /** 设成空：生产拒绝（和 .env 的要求一致），没带二次确认拒绝；通过返回空串 */
  private String checkEmpty(boolean confirmEmpty) {
    if (!allowEmptyCountries) {
      throw invalid(EXCLUDED_COUNTRIES, "生产环境不接受的国家 / 地区至少填 1 个（和 CRM_EXCLUDED_COUNTRIES 的要求一样）", Map.of("reason", EMPTY_IN_PRODUCTION));
    }
    if (!confirmEmpty) throw invalid(EXCLUDED_COUNTRIES, "清单为空表示不排除任何国家 / 地区，要再确认一次", Map.of("reason", EMPTY_NEEDS_CONFIRM));
    return "";
  }

  private static BizException stale(String key, long expected, long now) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("key", key);
    m.put("expected", expected);
    if (now >= 0) m.put("current", now);
    return new BizException(409, "PARAM_STALE", "这个参数已被别人改过，请刷新后再改", m);
  }

  /** 校验并规范写法；不合格抛 400 PARAM_INVALID（带 key，国家认不出时带 unknown） */
  public static String normalize(String key, String raw) {
    String v = raw == null ? "" : raw.strip();
    switch (key) {
      case EXCLUDED_COUNTRIES -> {
        Set<String> codes = parseCountries(v);
        if (codes.isEmpty()) throw invalid(key, "不接受的国家 / 地区至少填 1 个", Map.of());
        List<String> unknown = codes.stream().filter(c -> !ISO_COUNTRIES.contains(c)).sorted().toList();
        if (!unknown.isEmpty()) throw invalid(key, "认不出的国家 / 地区代码：" + String.join("、", unknown) + "（要 ISO 3166-1 两位字母，例如 US、KP）", Map.of("unknown", unknown));
        String joined = String.join(",", codes);
        if (joined.length() > SysParams.MAX_LEN) throw invalid(key, "清单太长（最多 " + SysParams.MAX_LEN + " 个字）", Map.of());
        return joined;
      }
      case ACCOUNT_LIMIT -> {
        Integer n = intOrNull(v, ACCOUNT_LIMIT_MIN, ACCOUNT_LIMIT_MAX);
        if (n == null) throw invalid(key, "每个客户最多几个账号要填 " + ACCOUNT_LIMIT_MIN + "～" + ACCOUNT_LIMIT_MAX + " 的整数", Map.of());
        return Integer.toString(n);
      }
      case LARGE_AMOUNT -> {
        BigDecimal m = moneyOrNull(v, false);
        if (m == null) throw invalid(key, "单笔大额门槛要大于 0、最多两位小数", Map.of());
        return m.toPlainString();
      }
      case LARGE_TIER -> {
        BigDecimal m = moneyOrNull(v, true);
        if (m == null) throw invalid(key, "当天累计每档要是大于 0 的整数金额", Map.of());
        return m.toPlainString();
      }
      case CLAIM_MINUTES -> {
        Integer n = intOrNull(v, CLAIM_MINUTES_MIN, CLAIM_MINUTES_MAX);
        if (n == null) throw invalid(key, "领取自动放回要填 " + CLAIM_MINUTES_MIN + "～" + CLAIM_MINUTES_MAX + " 分钟的整数", Map.of());
        return Integer.toString(n);
      }
      case REGISTER_IP_PER_HOUR -> {
        Integer n = intOrNull(v, REGISTER_IP_MIN, REGISTER_IP_HOUR_MAX);
        if (n == null) throw invalid(key, "每小时注册上限要填 " + REGISTER_IP_MIN + "～" + REGISTER_IP_HOUR_MAX + " 的整数", Map.of());
        return Integer.toString(n);
      }
      case REGISTER_IP_PER_DAY -> {
        Integer n = intOrNull(v, REGISTER_IP_MIN, REGISTER_IP_DAY_MAX);
        if (n == null) throw invalid(key, "每天注册上限要填 " + REGISTER_IP_MIN + "～" + REGISTER_IP_DAY_MAX + " 的整数", Map.of());
        return Integer.toString(n);
      }
      default -> throw new BizException(404, "PARAM_NOT_FOUND", "没有这个系统参数");
    }
  }

  // ---------- 第一次迁移：.env 导入一次 ----------

  @EventListener(ApplicationReadyEvent.class)
  void onReady() {
    if (!importEnv) return;
    try {
      importFromEnv();
    } catch (RuntimeException e) {
      // 导入失败不挡启动：读的时候照样退回 .env，下次启动再导
      log.error("系统参数从 .env 导入失败，这次照用 .env 的值，下次启动再导：{}", e.toString());
    }
  }

  /** 每个还没有行的参数，把现在生效的 .env / 默认值插进去，各写一条高危审计；返回导入了哪些键 */
  public List<String> importFromEnv() {
    List<String> done = new ArrayList<>();
    tx.executeWithoutResult(s -> {
      for (String k : KEYS) {
        Source src = fallbackSource(k);
        if (k.equals(EXCLUDED_COUNTRIES) && parseCountries(envCountries).isEmpty()) continue; // .env 没填：不导入，后台填了才有
        String v = fallback(k);
        if (!params.insertIfAbsent(k, v, null)) continue;
        audit.write(new Audit.Entry(Audit.Actor.system(), "系统", "sys_param", k, "导入系统参数", null, Map.of("value", v),
            Map.of("source", src.name()), null, "第一次迁移：从 " + (src == Source.ENV ? ".env" : "代码默认值") + " 导入", true));
        done.add(k);
      }
    });
    invalidate();
    if (!done.isEmpty()) log.info("系统参数从 .env / 默认值导入：{}", done);
    return done;
  }

  // ---------- 内部 ----------

  /** 后台的值（有行、而且读得懂）；没有返回 null */
  private String admin(String key) {
    SysParams.Row r = rows(false).get(key);
    return r != null && valid(key, r.value()) ? r.value() : null;
  }

  private String current(String key) {
    String a = admin(key);
    return a != null ? normalizeQuiet(key, a) : fallback(key);
  }

  private String fallback(String key) {
    return switch (key) {
      case EXCLUDED_COUNTRIES -> String.join(",", parseCountries(envCountries));
      case ACCOUNT_LIMIT -> Integer.toString(DEFAULT_ACCOUNT_LIMIT);
      case LARGE_AMOUNT -> DEFAULT_LARGE_AMOUNT.toPlainString();
      case LARGE_TIER -> DEFAULT_LARGE_TIER.toPlainString();
      case CLAIM_MINUTES -> Integer.toString(envClaimMinutes);
      case REGISTER_IP_PER_HOUR -> Integer.toString(envRegisterPerHour);
      case REGISTER_IP_PER_DAY -> Integer.toString(envRegisterPerDay);
      default -> throw new IllegalArgumentException(key);
    };
  }

  private Source fallbackSource(String key) {
    return switch (key) {
      case EXCLUDED_COUNTRIES, CLAIM_MINUTES, REGISTER_IP_PER_HOUR, REGISTER_IP_PER_DAY -> Source.ENV;
      default -> Source.DEFAULT;
    };
  }

  private boolean valid(String key, String v) {
    if (EXCLUDED_COUNTRIES.equals(key) && v != null && v.isEmpty()) return allowEmptyCountries; // 后台明确设成"不排除任何国家"
    try {
      normalize(key, v);
      return true;
    } catch (BizException e) {
      return false;
    }
  }

  private String normalizeQuiet(String key, String v) {
    return EXCLUDED_COUNTRIES.equals(key) && v.isEmpty() ? "" : normalize(key, v);
  }

  private Map<String, SysParams.Row> rows(boolean fresh) {
    if (params == null) return Map.of();
    Cached c = cached;
    long now = System.nanoTime();
    if (!fresh && c != null && now - c.at() < CACHE_NANOS) return c.rows();
    Map<String, SysParams.Row> r = params.getAll(KEYS);
    cached = new Cached(now, r);
    return r;
  }

  private void invalidate() {
    cached = null;
  }

  /** 丢掉 1 秒缓存，下次读直接查库（手工改了 sys_param 之后用；测试用） */
  public void refresh() {
    invalidate();
  }

  /** 逗号、分号、空白分隔，去空、转大写、去重、排序（规范写法用 "," 连） */
  public static Set<String> parseCountries(String spec) {
    if (spec == null || spec.isBlank()) return Set.of();
    return Arrays.stream(spec.split("[,;\\s]+")).map(s -> s.strip().toUpperCase(Locale.ROOT)).filter(s -> !s.isEmpty())
        .collect(Collectors.toCollection(TreeSet::new));
  }

  private static Integer intOrNull(String v, int min, int max) {
    if (v == null || v.isEmpty() || v.length() > 9 || !v.chars().allMatch(c -> c >= '0' && c <= '9')) return null;
    int n = Integer.parseInt(v);
    return n < min || n > max ? null : n;
  }

  private static BigDecimal moneyOrNull(String v, boolean whole) {
    // 严格写法（crm-accept-fix#1：科学计数、全角数字都不算，和资金入口同一个 Amounts.wellFormed）
    if (v == null || v.isEmpty() || v.length() > 20 || !app.crm.common.money.Amounts.wellFormed(v)) return null;
    BigDecimal m = new BigDecimal(v);
    if (m.signum() <= 0 || m.compareTo(AMOUNT_MAX) > 0) return null;
    if (whole) {
      if (m.stripTrailingZeros().scale() > 0) return null;
      return m.setScale(0, RoundingMode.UNNECESSARY);
    }
    if (m.stripTrailingZeros().scale() > 2) return null;
    return m.setScale(2, RoundingMode.UNNECESSARY);
  }

  private static BizException invalid(String key, String msg, Map<String, Object> extra) {
    Map<String, Object> m = new LinkedHashMap<>(extra);
    m.put("key", key);
    return new BizException(400, "PARAM_INVALID", msg, m);
  }
}
