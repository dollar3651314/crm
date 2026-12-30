package app.crm.funds.withdraw;

import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.common.param.SysParams;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * B4-4 出金设置（R-05-02）：出金开关、单笔下限 / 上限、每日上限、补单冻结时长、每分钟提交次数；
 * 第 7 批 B7-7 加"改邮箱后多少小时内不能出金"（默认 24，D-Q12、AC-05-53）。
 *
 * <p>参数存在 {@code sys_param}，键名固定；所有读取都取当次值，改完立即生效。修改要原因、写审计（沿用入金设置 XT-05 的先例）。
 */
@Service
public class WithdrawSettings {
  public static final String ENABLED = "withdraw.enabled";
  public static final String MIN = "withdraw.min";
  public static final String MAX_PER_TX = "withdraw.max-per-tx";
  public static final String MAX_PER_DAY = "withdraw.max-per-day";
  public static final String MAKEUP_HOLD_HOURS = "withdraw.makeup-hold-hours";
  public static final String RATE_PER_MINUTE = "withdraw.rate-per-minute";
  public static final String EMAIL_CHANGE_HOLD_HOURS = "withdraw.email-change-hold-hours";

  public static final BigDecimal DEFAULT_MIN = new BigDecimal("10.00");
  public static final BigDecimal DEFAULT_MAX_PER_TX = new BigDecimal("50000.00");
  public static final BigDecimal DEFAULT_MAX_PER_DAY = new BigDecimal("100000.00");
  public static final int DEFAULT_MAKEUP_HOLD_HOURS = 24;
  public static final int DEFAULT_RATE_PER_MINUTE = 3;
  public static final int DEFAULT_EMAIL_CHANGE_HOLD_HOURS = 24;

  private final SysParams params;
  private final Audit audit;
  private final org.springframework.beans.factory.ObjectProvider<app.crm.restore.api.RestoreOrphans> orphans;

  public WithdrawSettings(SysParams params, Audit audit, org.springframework.beans.factory.ObjectProvider<app.crm.restore.api.RestoreOrphans> orphans) {
    this.params = params;
    this.audit = audit;
    this.orphans = orphans;
  }

  public record Snapshot(boolean enabled, BigDecimal min, BigDecimal maxPerTx, BigDecimal maxPerDay,
      int makeupHoldHours, int ratePerMinute, int emailChangeHoldHours) {}

  /** 当前设置；参数缺失 / 被写坏时退回任务书默认值，不让一行动过的手工 SQL 把出金整个打挂。 */
  public Snapshot snapshot() {
    return new Snapshot(
        bool(params.get(ENABLED).orElse(null), true),
        decimal(params.get(MIN).orElse(null), DEFAULT_MIN),
        decimal(params.get(MAX_PER_TX).orElse(null), DEFAULT_MAX_PER_TX),
        decimal(params.get(MAX_PER_DAY).orElse(null), DEFAULT_MAX_PER_DAY),
        integer(params.get(MAKEUP_HOLD_HOURS).orElse(null), DEFAULT_MAKEUP_HOLD_HOURS),
        integer(params.get(RATE_PER_MINUTE).orElse(null), DEFAULT_RATE_PER_MINUTE),
        integer(params.get(EMAIL_CHANGE_HOLD_HOURS).orElse(null), DEFAULT_EMAIL_CHANGE_HOLD_HOURS));
  }

  /** 只读单个值给主路径用，避免一次提交读六次表。 */
  public int makeupHoldHours() {
    return integer(params.get(MAKEUP_HOLD_HOURS).orElse(null), DEFAULT_MAKEUP_HOLD_HOURS);
  }

  @Transactional
  public Snapshot update(boolean enabled, BigDecimal min, BigDecimal maxPerTx, BigDecimal maxPerDay,
      int makeupHoldHours, int ratePerMinute, int emailChangeHoldHours, String reason, long staffId, String staffName, String ip) {
    Snapshot before = snapshot();
    if (reason == null || reason.isBlank()) throw new BizException(400, "REASON_REQUIRED", "请填写修改原因");
    if (reason.length() > SysParams.MAX_LEN) throw new BizException(400, "REASON_TOO_LONG", "原因最多 " + SysParams.MAX_LEN + " 个字");
    if (min == null || min.signum() <= 0) throw new BizException(400, "WITHDRAW_MIN_INVALID", "单笔下限必须大于 0");
    if (maxPerTx == null || maxPerTx.signum() <= 0) throw new BizException(400, "WITHDRAW_MAX_INVALID", "单笔上限必须大于 0");
    if (maxPerDay == null || maxPerDay.signum() <= 0) throw new BizException(400, "WITHDRAW_DAY_MAX_INVALID", "每日上限必须大于 0");
    if (min.compareTo(maxPerTx) > 0) throw new BizException(400, "WITHDRAW_RANGE_INVALID", "单笔下限不能高于单笔上限");
    if (maxPerTx.compareTo(maxPerDay) > 0) throw new BizException(400, "WITHDRAW_RANGE_INVALID", "单笔上限不能高于每日上限");
    // crm-regression-fix-a#1 X09 扫同类：下限 ≤ 单笔上限 ≤ 每日上限，查每日上限就够；超过金额列能存的数以前会在比较 / 写库时出错
    if (maxPerDay.compareTo(app.crm.common.money.Amounts.MAX) > 0) {
      throw new BizException(400, "WITHDRAW_DAY_MAX_INVALID", "每日上限最多 " + app.crm.common.money.Amounts.MAX.toPlainString(),
          java.util.Map.of("reason", app.crm.common.money.Amounts.TOO_LARGE, "max", app.crm.common.money.Amounts.MAX.toPlainString()));
    }
    if (makeupHoldHours < 1 || makeupHoldHours > 168) throw new BizException(400, "WITHDRAW_HOLD_INVALID", "补单限制时长需在 1～168 小时");
    if (ratePerMinute < 1 || ratePerMinute > 60) throw new BizException(400, "WITHDRAW_RATE_INVALID", "每分钟提交次数需在 1～60 次");
    if (emailChangeHoldHours < 1 || emailChangeHoldHours > 168) {
      throw new BizException(400, "WITHDRAW_EMAIL_HOLD_INVALID", "改邮箱后禁止出金时长需在 1～168 小时");
    }

    // 第 7 批 B7-5（R-43-08）：还有没了结的恢复后孤儿差异，出金开关打不开（关着的不能打开；开着的照常可改别的项）；恢复确认后也一直有效
    if (enabled && !before.enabled()) {
      app.crm.restore.api.RestoreOrphans o = orphans.getIfAvailable();
      int open = o == null ? 0 : o.notDone().size();
      if (open > 0) {
        throw new BizException(409, "RESTORE_ORPHANS_OPEN", "还有 " + open + " 条恢复后孤儿差异未处理，出金开关打不开",
            Map.of("count", open, "reason", "WITHDRAW")); // reason：后台按开关取文案（err.RESTORE_ORPHANS_OPEN_WITHDRAW）
      }
    }
    Snapshot after = new Snapshot(enabled, money(min), money(maxPerTx), money(maxPerDay), makeupHoldHours, ratePerMinute, emailChangeHoldHours);
    Map<String, Object> beforeMap = map(before);
    Map<String, Object> afterMap = map(after);
    params.set(ENABLED, Boolean.toString(enabled), staffId);
    params.set(MIN, after.min().toPlainString(), staffId);
    params.set(MAX_PER_TX, after.maxPerTx().toPlainString(), staffId);
    params.set(MAX_PER_DAY, after.maxPerDay().toPlainString(), staffId);
    params.set(MAKEUP_HOLD_HOURS, Integer.toString(makeupHoldHours), staffId);
    params.set(RATE_PER_MINUTE, Integer.toString(ratePerMinute), staffId);
    params.set(EMAIL_CHANGE_HOLD_HOURS, Integer.toString(emailChangeHoldHours), staffId);
    audit.write(new Audit.Entry(Audit.Actor.staff(staffId, staffName), "系统", "sys_param", "withdraw",
        "改出金设置", beforeMap, afterMap, Map.of("reason", reason), ip, reason, true));
    return after;
  }

  private static Map<String, Object> map(Snapshot s) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("enabled", s.enabled());
    m.put("min", s.min().toPlainString());
    m.put("maxPerTx", s.maxPerTx().toPlainString());
    m.put("maxPerDay", s.maxPerDay().toPlainString());
    m.put("makeupHoldHours", s.makeupHoldHours());
    m.put("ratePerMinute", s.ratePerMinute());
    m.put("emailChangeHoldHours", s.emailChangeHoldHours());
    return m;
  }

  private static BigDecimal money(BigDecimal v) {
    return v.setScale(2, java.math.RoundingMode.DOWN);
  }

  private static BigDecimal decimal(String raw, BigDecimal fallback) {
    if (raw == null || raw.isBlank()) return fallback;
    try {
      BigDecimal v = new BigDecimal(raw.strip());
      return v.signum() > 0 ? v : fallback;
    } catch (NumberFormatException e) {
      return fallback;
    }
  }

  private static int integer(String raw, int fallback) {
    if (raw == null || raw.isBlank()) return fallback;
    try {
      int v = Integer.parseInt(raw.strip());
      return v > 0 ? v : fallback;
    } catch (NumberFormatException e) {
      return fallback;
    }
  }

  private static boolean bool(String raw, boolean fallback) {
    if (raw == null || raw.isBlank()) return fallback;
    return "1".equals(raw.strip()) || "true".equalsIgnoreCase(raw.strip());
  }
}
