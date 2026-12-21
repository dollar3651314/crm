package app.crm.common.time;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 时钟样本健康（B147；技术方案 10.5 末段"偏差样本旧了怎么办"，{@code 99-待Amos决定.md} N4 默认；B5-2 开工前我方先给）。
 * 只读 {@code clock_sample}（表归 common），不写库；提醒由 mtsync 的 {@code ClockAlerts} 每分钟取样后按这里的结果写进 MT5 提醒。
 *
 * <ul>
 *   <li><b>旧</b>（{@link Status#stale}）：最近一条样本离 crm 时钟"现在"超过 {@link #STALE_AFTER}（10 分钟），或一条都没有 → 发提醒；
 *       <b>不挡审批、不停算佣</b>，生效时刻照常用最后一次测得的偏差。</li>
 *   <li><b>偏差太大</b>（{@link Status#skewTooLarge}）：最近一条的偏差绝对值 &gt; {@link #MAX_SKEW}（60 秒）→ 高级提醒 + 暂停算佣。</li>
 *   <li><b>跳变</b>（{@link Status#jumped}）：最近两条样本（按写入先后，即 id）的偏差相差 &gt; {@link #MAX_JUMP}（30 秒）→ 高级提醒 + 暂停算佣。</li>
 *   <li><b>暂停算佣</b>（{@link Status#calcPaused}）= 偏差太大或跳变；<b>不暂停审批</b>。暂停不存状态、每次现算：最近两条样本都在 60 秒内且互相差 ≤ 30 秒
 *       （即跳变后再来一条和新值一致的样本）就自动恢复，算佣从游标接着算（Amos 12-21 定：自动恢复）。B5-2 每一轮开始先调 {@link #check()}（{@code rebate.internal.CommissionCalcService#runRound}，
 *       {@code arch/CalcPauseGateTest} 守），{@code calcPaused()} 为真这一轮不拉不算、游标不动。</li>
 * </ul>
 * 边界：正好 10 分钟、正好 60 秒、正好 30 秒都<b>不算</b>（"超过"）。按 id 取最近两条，不按取样时刻排（crm 时钟回拨时取样时刻会倒着走，B149）。
 */
@Component
public class ClockHealth {
  /** 超过这么久没新样本 → 提醒（10.5） */
  public static final Duration STALE_AFTER = Duration.ofMinutes(10);
  /** 偏差绝对值超过这个 → 高级提醒 + 暂停算佣（10.5） */
  public static final Duration MAX_SKEW = Duration.ofSeconds(60);
  /** 相邻两条样本偏差变化超过这个 → 高级提醒 + 暂停算佣（10.5） */
  public static final Duration MAX_JUMP = Duration.ofSeconds(30);

  /**
   * 一次判断的结果。latestAtUtc / skewMs 是最近一条样本的取样时刻和偏差（没有样本时为 null）；
   * jumpMs 是最近两条的偏差差值（后 − 前，不到两条时为 null）。
   */
  public record Status(LocalDateTime latestAtUtc, Long skewMs, Long jumpMs, boolean stale, boolean skewTooLarge, boolean jumped) {
    /** 要不要暂停算佣（不暂停审批） */
    public boolean calcPaused() {
      return skewTooLarge || jumped;
    }
  }

  private final JdbcTemplate jdbc;
  private final Clock clock;

  public ClockHealth(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  /** 按库里最近两条样本和 crm 时钟"现在"判断 */
  public Status check() {
    List<ClockSamples.Sample> lastTwo = jdbc.query("SELECT sampled_at_utc, rtt_ms, skew_ms FROM clock_sample ORDER BY id DESC LIMIT 2",
        (rs, n) -> new ClockSamples.Sample(rs.getObject(1, LocalDateTime.class), rs.getInt(2), rs.getLong(3)));
    return judge(Instant.now(clock), lastTwo);
  }

  /** 纯计算：newestFirst 是最近的样本（按写入先后倒序，最多看前两条） */
  public static Status judge(Instant now, List<ClockSamples.Sample> newestFirst) {
    if (newestFirst.isEmpty()) return new Status(null, null, null, true, false, false);
    ClockSamples.Sample latest = newestFirst.get(0);
    boolean stale = Duration.between(latest.sampledAtUtc().toInstant(ZoneOffset.UTC), now).compareTo(STALE_AFTER) > 0;
    boolean tooLarge = Math.abs(latest.skewMs()) > MAX_SKEW.toMillis();
    Long jump = newestFirst.size() < 2 ? null : latest.skewMs() - newestFirst.get(1).skewMs();
    boolean jumped = jump != null && Math.abs(jump) > MAX_JUMP.toMillis();
    return new Status(latest.sampledAtUtc(), latest.skewMs(), jump, stale, tooLarge, jumped);
  }
}
