package app.crm.common.time;

import app.crm.common.error.BizException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import org.springframework.stereotype.Component;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 生效时刻函数（技术方案 10.5 第 1～4 条；说明书 34 的 T-4、T-5、T-11、T-13；第 5 批派工前我方先给，Amos 2026-12-20 定 Q2 A）。
 * 10.3 表里每个"会产生生效时刻"的入口（方案版本、链路额度、应用到 IB / 更换方案、换上级 / 改上级、IB 申请批准、销售分配……、同步发现改组）
 * <b>只用这一个函数</b>取生效时刻，不许自己拿 crm 时钟或别的办法算。
 *
 * <ol>
 *   <li>在审批（或写组变更段）的事务里，所有检查做完、就要写段 / 版本之前调 {@link #forReview()}（人工"通过 / 批准 / 确认"）或
 *       {@link #forGroupChange()}（同步发现改组），取 crm 时钟 s。</li>
 *   <li>生效时刻 = s + 最近一次偏差（{@link ClockSamples#latest()}），<b>向下取整到秒</b>，存进 {@code *_mt5_utc}；同时给出墙上时间、偏移，
 *       存进 {@code *_server}、{@code *_offset}（{@link Stamp}）。一条样本都没有时偏差按 0【推断，待统一修复清单】。</li>
 *   <li>落在夏令时结束那一小时（墙上 08:00～08:59 两遍，{@link ServerTime#inDstEndHour}）：人工操作 → 409 {@link #DST_END_HOUR}
 *       "夏令时切换中，请 09:00 后再批"，调用方事务回滚；改组 → 推到这一小时之后的第一秒（墙上 09:00:00）。
 *       "第一段不设起点"（开户、注册）不调这里，起点直接写空（T-13）。</li>
 *   <li>从取 s 到提交不能超过 {@link #MAX_HOLD}：取 s 时在当前事务上登记一个"提交前"回调，提交前<b>再取一次 crm 时钟</b>，
 *       现在 − s &gt; 30 秒就抛 409 {@link #STALE}、整个事务回滚（MySQL 没有事务级超时，Spring 的超时只在执行语句时查）。
 *       调用方另把事务超时设成 30 秒（10.5 第 4 条前半句）。</li>
 * </ol>
 * 必须在事务里调（没有事务抛 {@link IllegalTransactionStateException}，什么都不返回）。同一个事务里要几个段 / 版本共用一个生效时刻
 * （换上级，10.5 第 5 条）就只调一次、把 {@link Stamp} 传下去。
 *
 * <p>{@link #mt5Now()}、{@link #inDstEndHourNow()} 不取生效时刻、不登记回调，只给"按钮灰不灰"和审批中心"通过"前的判断用（审批中心按
 * {@code ApprovalTypeHandler.producesEffectiveTime()} 先判一次，处理器里取生效时刻时这里再判一次，以这里为准，10.5 第 3 条）。
 */
@Component
public class EffectiveTime {
  /** 从取 s 到提交最多多久（10.5 第 4 条） */
  public static final Duration MAX_HOLD = Duration.ofSeconds(30);
  /** 夏令时结束那一小时不能人工产生生效时刻（T-11） */
  public static final String DST_END_HOUR = "DST_END_HOUR";
  public static final String DST_END_HOUR_TEXT = "夏令时切换中，请 09:00 后再批";
  /** 取生效时刻到提交超过 30 秒（10.5 第 4 条） */
  public static final String STALE = "EFFECTIVE_TIME_STALE";

  /**
   * 一个生效时刻：crmAtUtc = 取的 crm 时钟 s（DATETIME(3)，存 {@code *_at_utc}）；mt5Utc = MT5 时钟 UTC 到秒（存 {@code *_mt5_utc}，比较一律用它）；
   * server = 墙上时间（存 {@code *_server}，显示用）；offset = 2 或 3（存 {@code *_offset}）。
   */
  public record Stamp(LocalDateTime crmAtUtc, LocalDateTime mt5Utc, LocalDateTime server, int offset) {
  }

  private final Clock clock;
  private final ClockSamples samples;

  public EffectiveTime(Clock clock, ClockSamples samples) {
    this.clock = clock;
    this.samples = samples;
  }

  /** 最近一次偏差（毫秒）；一条样本都没有按 0 */
  long skewMillis() {
    return samples.latest().map(ClockSamples.Sample::skewMs).orElse(0L);
  }

  /** 估计的 MT5 时钟"现在"（crm 时钟 + 最近一次偏差，毫秒，不取整） */
  public Instant mt5Now() {
    return Instant.now(clock).plusMillis(skewMillis());
  }

  /**
   * 业绩事件的"现在"（crm-a-batch#2#4，#294 审查 🟡4）：crmAtUtc = crm 时钟（存 {@code created_at}），mt5Utc = crm 时钟 + 最近一次偏差、向下取整到秒
   * （存 {@code event_mt5_utc}，和销售分配段起止同一把时钟、同一种取整，按段找人时边界一致）。不是生效时刻：不要求事务、不判夏令时（事件照常发生）、不登记 30 秒回调。
   */
  public Stamp forEvent() {
    Instant s = Instant.now(clock);
    return stamp(s, floorSecond(s.plusMillis(skewMillis())));
  }

  /**
   * 把过去某个 crm 时钟时刻换成 MT5 时钟（加最近一次偏差、向下取整到秒；crm-a-batch#2#4）：业绩事件的发生时刻是 crm 先记下的（例：开户请求发出时刻），
   * 换成和分配段同一把时钟再找段。偏差按最近一次样本（不是那一刻的样本：偏差变化慢，样本间隔内按不变算）。
   */
  public Instant mt5Of(Instant crmAt) {
    return floorSecond(crmAt.plusMillis(skewMillis()));
  }

  /** 现在（按 MT5 时钟）是不是夏令时结束那一小时：是的话会产生生效时刻的"通过"变灰、后端拒（T-11、R-16-10） */
  public boolean inDstEndHourNow() {
    return ServerTime.inDstEndHour(mt5Now());
  }

  /** 人工"通过 / 批准 / 确认"的生效时刻（10.5 第 1～4 条）。落进夏令时结束那一小时 → 409 {@link #DST_END_HOUR} */
  public Stamp forReview() {
    requireTx();
    Instant s = Instant.now(clock);
    Instant e = floorSecond(s.plusMillis(skewMillis()));
    if (ServerTime.inDstEndHour(e)) throw new BizException(409, DST_END_HOUR, DST_END_HOUR_TEXT);
    guardCommit(s);
    return stamp(s, e);
  }

  /** 同步发现改组的生效时刻（T-5、T-13）：落进夏令时结束那一小时 → 推到这一小时之后的第一秒（墙上 09:00:00） */
  public Stamp forGroupChange() {
    requireTx();
    Instant s = Instant.now(clock);
    Instant e = afterDstEndHour(floorSecond(s.plusMillis(skewMillis())));
    guardCommit(s);
    return stamp(s, e);
  }

  /** 落在夏令时结束那一小时里 → 这一小时之后的第一秒；不在 → 原样 */
  static Instant afterDstEndHour(Instant e) {
    if (!ServerTime.inDstEndHour(e)) return e;
    LocalDateTime wall = ServerTime.toWall(e);
    return ServerTime.toUtc(wall.toLocalDate().atTime(9, 0), null);
  }

  static Instant floorSecond(Instant t) {
    return t.truncatedTo(ChronoUnit.SECONDS);
  }

  static Stamp stamp(Instant s, Instant e) {
    return new Stamp(LocalDateTime.ofInstant(s, ZoneOffset.UTC), LocalDateTime.ofInstant(e, ZoneOffset.UTC), ServerTime.toWall(e), ServerTime.offsetHours(e));
  }

  private static void requireTx() {
    if (!TransactionSynchronizationManager.isActualTransactionActive() || !TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalTransactionStateException("生效时刻要在审批（或写组变更段）的事务里取（技术方案 10.5 第 1 条）");
    }
  }

  /** 提交前再取一次 crm 时钟：现在 − s &gt; 30 秒 → 抛异常、整个事务回滚（10.5 第 4 条） */
  private void guardCommit(Instant s) {
    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
      @Override
      public void beforeCommit(boolean readOnly) {
        Duration held = Duration.between(s, Instant.now(clock));
        if (held.compareTo(MAX_HOLD) > 0) {
          throw new BizException(409, STALE, "从取生效时刻到提交用了 " + held.toSeconds() + " 秒（超过 30 秒），已回滚，请重试");
        }
      }
    });
  }
}
