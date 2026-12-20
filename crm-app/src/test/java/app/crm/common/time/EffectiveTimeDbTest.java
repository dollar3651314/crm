package app.crm.common.time;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.error.BizException;
import app.crm.testsupport.MutableClock;
import app.crm.testsupport.TestClockConfig;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 生效时刻函数和时钟取样（技术方案 10.5 第 1～4 条、3.12 clock_sample；说明书 34 的 T-4、T-5、T-11、T-13；第 5 批派工前我方先给，Amos 2026-12-20 定 Q2 A）。
 * 连真库：取样写进 clock_sample、生效时刻读最近一条；"提交前超过 30 秒回滚"用同一事务里写的一行看回滚了没有。
 * 每个用例先清空 clock_sample（只有这里写它），时钟用可设定时钟。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-effective-time")
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class EffectiveTimeDbTest {
  @Autowired
  MutableClock clock;
  @Autowired
  ClockSamples samples;
  @Autowired
  EffectiveTime effective;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PlatformTransactionManager txm;

  @BeforeEach
  void clean() {
    jdbc.update("DELETE FROM clock_sample");
    clock.set(Instant.parse("2026-12-09T08:00:00Z"));
  }

  static long mt5Seconds(Instant utc) {
    return ServerTime.toMt5Seconds(utc);
  }

  /** 造一条偏差 = skewMs 的样本：t1 = t2 = 时钟现在，MT5 墙上时间 = 现在 + skew（到秒） */
  void sampleWithSkew(long skewSeconds) {
    Instant now = clock.instant();
    assertThat(samples.record(now, now, mt5Seconds(now.plusSeconds(skewSeconds)), 120)).isPresent();
  }

  <T> T tx(java.util.function.Supplier<T> body) {
    return new TransactionTemplate(txm).execute(s -> body.get());
  }

  @Test
  @DisplayName("取样（10.5）：偏差 = UTC(w) − (t1 + t2) / 2，记进 clock_sample；往返超过 2 秒、t2 早于 t1 不记")
  void 取样() {
    Instant t1 = Instant.parse("2026-12-09T08:00:00.000Z");
    Instant t2 = Instant.parse("2026-12-09T08:00:01.000Z");
    // MT5 墙上 10:00:03（12 月 GMT+2）= UTC 08:00:03；中点 08:00:00.500 → 偏差 +2500 毫秒
    var s = samples.record(t1, t2, mt5Seconds(Instant.parse("2026-12-09T08:00:03Z")), 120).orElseThrow();
    assertThat(s.skewMs()).isEqualTo(2500);
    assertThat(s.rttMs()).isEqualTo(1000);
    var row = jdbc.queryForMap("SELECT sampled_at_utc, mt5_server_time, mt5_tz_minutes, rtt_ms, skew_ms FROM clock_sample");
    assertThat(row.get("sampled_at_utc")).isEqualTo(LocalDateTime.parse("2026-12-09T08:00:00.500"));
    assertThat(row.get("mt5_server_time")).isEqualTo(LocalDateTime.parse("2026-12-09T10:00:03"));
    assertThat(((Number) row.get("mt5_tz_minutes")).intValue()).isEqualTo(120);
    assertThat(((Number) row.get("skew_ms")).longValue()).isEqualTo(2500);
    assertThat(samples.latest().orElseThrow().skewMs()).isEqualTo(2500);

    assertThat(samples.record(t1, t1.plusMillis(2001), mt5Seconds(t1), null)).as("往返 2.001 秒").isEmpty();
    assertThat(samples.record(t1, t1.plusMillis(2000), mt5Seconds(t1), null)).as("往返正好 2 秒照记").isPresent();
    assertThat(samples.record(t2, t1, mt5Seconds(t1), null)).as("t2 早于 t1").isEmpty();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM clock_sample", Integer.class)).isEqualTo(2);
  }

  @Test
  @DisplayName("取样：MT5 墙上时间落在夏令时结束那一小时（两个可能的 UTC）取离中点近的那遍；落在开始那天不存在的那一小时，样本丢掉")
  void 取样夏令时() {
    clock.set(Instant.parse("2026-11-01T06:00:00Z")); // 保留 30 天按 crm 时钟删，时钟拨到样本那天
    // 2026-11-01 墙上 08:30 两遍：第一遍 UTC 05:30（GMT+3），第二遍 UTC 06:30（GMT+2）
    long wall0830 = ServerTime.toMt5Seconds(Instant.parse("2026-11-01T05:30:00Z"));
    assertThat(wall0830).isEqualTo(ServerTime.toMt5Seconds(Instant.parse("2026-11-01T06:30:00Z")));
    Instant first = Instant.parse("2026-11-01T05:30:01Z");
    assertThat(samples.record(first, first, wall0830, 180).orElseThrow().skewMs()).as("中点在第一遍").isEqualTo(-1000);
    Instant second = Instant.parse("2026-11-01T06:29:58Z");
    assertThat(samples.record(second, second, wall0830, 120).orElseThrow().skewMs()).as("中点在第二遍").isEqualTo(2000);
    // 2026-03-08 墙上 09:30 不存在（08:59:59 直接跳到 10:00:00）
    long missing = java.time.LocalDateTime.parse("2026-03-08T09:30:00").toEpochSecond(java.time.ZoneOffset.UTC);
    Instant t = Instant.parse("2026-03-08T07:00:00Z");
    assertThat(samples.record(t, t, missing, 120)).isEmpty();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM clock_sample", Integer.class)).isEqualTo(2);
  }

  @Test
  @DisplayName("取样保留 30 天（3.12）：写新样本时删 30 天前的")
  void 保留三十天() {
    jdbc.update("INSERT INTO clock_sample (sampled_at_utc, mt5_server_time, rtt_ms, skew_ms) VALUES (?, ?, 0, 0), (?, ?, 0, 0)",
        LocalDateTime.parse("2026-11-09T07:59:59"), LocalDateTime.parse("2026-11-09T09:59:59"),
        LocalDateTime.parse("2026-11-09T08:00:01"), LocalDateTime.parse("2026-11-09T10:00:01"));
    sampleWithSkew(0);
    assertThat(jdbc.queryForList("SELECT sampled_at_utc FROM clock_sample ORDER BY sampled_at_utc", LocalDateTime.class))
        .containsExactly(LocalDateTime.parse("2026-11-09T08:00:01"), LocalDateTime.parse("2026-12-09T08:00:00"));
  }

  @Test
  @DisplayName("生效时刻（10.5 第 2 条、T-4）：crm 时钟 s + 最近一次偏差，向下取整到秒；同时给墙上时间、偏移，crm 时钟 s 原样（毫秒）")
  void 生效时刻() {
    sampleWithSkew(2);
    clock.set(Instant.parse("2026-12-09T08:10:00.999Z"));
    EffectiveTime.Stamp st = tx(effective::forReview);
    assertThat(st.crmAtUtc()).isEqualTo(LocalDateTime.parse("2026-12-09T08:10:00.999"));
    assertThat(st.mt5Utc()).as("08:10:00.999 + 2 秒 → 08:10:02.999 → 向下取整 08:10:02").isEqualTo(LocalDateTime.parse("2026-12-09T08:10:02"));
    assertThat(st.server()).isEqualTo(LocalDateTime.parse("2026-12-09T10:10:02"));
    assertThat(st.offset()).isEqualTo(2);
    // 用最近一条（偏差变了，跟着变）
    sampleWithSkew(-5);
    assertThat(samples.latest().orElseThrow().skewMs()).as("MT5 的 Time 只到秒：08:09:55 − 08:10:00.999").isEqualTo(-5999);
    assertThat(tx(effective::forReview).mt5Utc()).isEqualTo(LocalDateTime.parse("2026-12-09T08:09:55"));
    // 夏令（7 月 GMT+3）；最近一条样本仍是上面那条：墙上时间到秒，偏差 −5.999 秒
    clock.set(Instant.parse("2026-07-01T12:00:00.400Z"));
    EffectiveTime.Stamp summer = tx(effective::forReview);
    assertThat(summer.mt5Utc()).isEqualTo(LocalDateTime.parse("2026-07-01T11:59:54"));
    assertThat(summer.server()).isEqualTo(LocalDateTime.parse("2026-07-01T14:59:54"));
    assertThat(summer.offset()).isEqualTo(3);
  }

  @Test
  @DisplayName("生效时刻：一条样本都没有时偏差按 0【推断】")
  void 没有样本() {
    clock.set(Instant.parse("2026-12-09T08:10:00.500Z"));
    assertThat(tx(effective::forReview).mt5Utc()).isEqualTo(LocalDateTime.parse("2026-12-09T08:10:00"));
    assertThat(effective.mt5Now()).isEqualTo(Instant.parse("2026-12-09T08:10:00.500Z"));
  }

  @Test
  @DisplayName("生效时刻必须在事务里取（10.5 第 1 条）：没有事务 → IllegalTransactionStateException")
  void 要在事务里() {
    assertThatThrownBy(effective::forReview).isInstanceOf(IllegalTransactionStateException.class);
    assertThatThrownBy(effective::forGroupChange).isInstanceOf(IllegalTransactionStateException.class);
  }

  @Test
  @DisplayName("T-11（10.5 第 3 条）：人工通过的生效时刻落在夏令时结束那天墙上 08:00～08:59（两遍）→ 409 DST_END_HOUR，事务回滚；07:59:59、09:00:00 照常。"
      + "按 MT5 时钟判（crm 时钟 04:59:59 + 偏差 1 秒 = 05:00:00 就算进来了）")
  void 夏令时结束那一小时人工拒() {
    for (String at : List.of("2026-11-01T05:00:00Z", "2026-11-01T05:40:00Z", "2026-11-01T06:10:00Z", "2026-11-01T06:59:59.999Z")) {
      clock.set(Instant.parse(at));
      assertThat(effective.inDstEndHourNow()).as(at).isTrue();
      long before = rows();
      assertThatThrownBy(() -> tx(() -> {
        insertMarker();
        return effective.forReview();
      })).as(at).isInstanceOfSatisfying(BizException.class, e -> {
        assertThat(e.status()).isEqualTo(409);
        assertThat(e.code()).isEqualTo("DST_END_HOUR");
        assertThat(e.getMessage()).isEqualTo("夏令时切换中，请 09:00 后再批");
      });
      assertThat(rows()).as(at + " 回滚").isEqualTo(before);
    }
    for (String at : List.of("2026-11-01T04:59:59.999Z", "2026-11-01T07:00:00Z")) {
      clock.set(Instant.parse(at));
      assertThat(effective.inDstEndHourNow()).as(at).isFalse();
      assertThat(tx(effective::forReview)).as(at).isNotNull();
    }
    clock.set(Instant.parse("2026-11-01T04:59:59Z"));
    sampleWithSkew(1);
    assertThat(effective.inDstEndHourNow()).isTrue();
    assertThatThrownBy(() -> tx(effective::forReview)).isInstanceOf(BizException.class);
  }

  @Test
  @DisplayName("T-13（10.5 第 3 条）：同步发现改组的生效时刻落在夏令时结束那一小时 → 推到 UTC 07:00:00 = 墙上 09:00:00（GMT+2）；之外不动")
  void 改组推到九点() {
    clock.set(Instant.parse("2026-11-01T05:30:00Z"));
    EffectiveTime.Stamp st = tx(effective::forGroupChange);
    assertThat(st.mt5Utc()).isEqualTo(LocalDateTime.parse("2026-11-01T07:00:00"));
    assertThat(st.server()).isEqualTo(LocalDateTime.parse("2026-11-01T09:00:00"));
    assertThat(st.offset()).isEqualTo(2);
    assertThat(st.crmAtUtc()).isEqualTo(LocalDateTime.parse("2026-11-01T05:30:00"));
    clock.set(Instant.parse("2026-11-01T06:59:59Z"));
    assertThat(tx(effective::forGroupChange).mt5Utc()).isEqualTo(LocalDateTime.parse("2026-11-01T07:00:00"));
    clock.set(Instant.parse("2026-11-01T04:59:59Z"));
    assertThat(tx(effective::forGroupChange).mt5Utc()).isEqualTo(LocalDateTime.parse("2026-11-01T04:59:59"));
    clock.set(Instant.parse("2026-11-01T07:00:01Z"));
    assertThat(tx(effective::forGroupChange).mt5Utc()).isEqualTo(LocalDateTime.parse("2026-11-01T07:00:01"));
  }

  @Test
  @DisplayName("10.5 第 4 条：取生效时刻到提交超过 30 秒 → 提交前再取 crm 时钟、抛 409 EFFECTIVE_TIME_STALE，整个事务回滚；正好 30 秒照常提交")
  void 超过三十秒回滚() {
    long before = rows();
    assertThatThrownBy(() -> tx(() -> {
      EffectiveTime.Stamp st = effective.forReview();
      insertMarker();
      clock.advance(Duration.ofSeconds(30).plusMillis(1));
      return st;
    })).isInstanceOfSatisfying(BizException.class, e -> {
      assertThat(e.status()).isEqualTo(409);
      assertThat(e.code()).isEqualTo("EFFECTIVE_TIME_STALE");
    });
    assertThat(rows()).as("回滚").isEqualTo(before);
    assertThatThrownBy(() -> tx(() -> {
      EffectiveTime.Stamp st = effective.forGroupChange();
      insertMarker();
      clock.advance(Duration.ofMinutes(5));
      return st;
    })).isInstanceOf(BizException.class);
    assertThat(rows()).as("改组同样回滚").isEqualTo(before);
    tx(() -> {
      EffectiveTime.Stamp st = effective.forReview();
      insertMarker();
      clock.advance(Duration.ofSeconds(30));
      return st;
    });
    assertThat(rows()).as("正好 30 秒提交了").isEqualTo(before + 1);
  }

  /** 同一事务里写一行，看提交 / 回滚（用 clock_sample 本身，只有这里写） */
  void insertMarker() {
    jdbc.update("INSERT INTO clock_sample (sampled_at_utc, mt5_server_time, rtt_ms, skew_ms) VALUES ('2000-01-01 00:00:00', '2000-01-01 02:00:00', 0, 0)");
  }

  long rows() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM clock_sample WHERE sampled_at_utc = '2000-01-01 00:00:00'", Long.class);
  }
}
