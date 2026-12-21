package app.crm.rebate.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.common.time.ServerTime;
import app.crm.customer.api.Customers;
import app.crm.rebate.api.CommissionCalcOps;
import app.crm.rebate.api.CommissionCalcOps.Item;
import app.crm.testsupport.MutableClock;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 契约 E 的公共部分（第 5 批 B5-2 派工前，我方写，外包原样放进仓库、不许改）。
 *
 * <p>每个用例自己造一套（库是共用的，名字、号码都用新的）：
 * <pre>
 *   A（顶级）─ B ─ C        链底 C：A 1.00 / B 3.00 / C 6.00（产品组格）；A 1.00 / B 2.75 / C 6.25（单个产品格 gbp）
 *          └ D             链底 B：A 1.00 / B 9.00；链底 D：A 1.00 / D 7.00
 *   方案上限：用户组 group × 产品组 Forex\Major 10.00；group × 单个产品 gbp 10.00
 *   账号：budi（上级 C）、cOwn（C 本人的，段里记上级 B，F9）、aOwn（A 本人的，没有上级）、sari（自然流量，没有上级，F8）
 * </pre>
 * B5-1 的表（V35，已合进 staging、只加不改）直接插、生效时刻 2026-01-01 起；B5-2 自己的表（账号归属段、组段、游标）经 {@link CommissionCalcFixture}。
 * MT5 一端换成 {@link CommissionCalcMt5Fake}；时钟用可设定时钟，每个用例往后挪一天（2027-01 起，不碰夏令时），游标设到"现在 − 30 分钟"。
 * 每个用例前后清 {@code clock_sample}（偏差 = 0，不暂停算佣）、删自己插的 {@code mt_symbol}（MtSyncDbTest 数总行数）。
 */
abstract class CommissionCalcContractSupport {
  static final AtomicLong SEQ = new AtomicLong(System.currentTimeMillis() % 1_000_000_000L * 1000);
  static final AtomicLong DAY = new AtomicLong();
  static final Instant BASE = Instant.parse("2027-01-04T10:00:00Z");
  static final LocalDateTime FROM = LocalDateTime.parse("2026-01-01T00:00:00");

  @Autowired
  CommissionCalcOps ops;
  @Autowired
  CommissionCalcFixture fixture;
  @Autowired
  CommissionCalcMt5Fake mt5;
  @Autowired
  Hook hook;
  @Autowired
  MutableClock clock;
  @Autowired
  Customers customers;
  @Autowired
  JdbcTemplate jdbc;

  /** 测试钩子：默认什么都不做，用例里换成要做的事 */
  static final class Hook implements CommissionCalcOps.AfterDealHook {
    volatile LongConsumer action = d -> {};

    @Override
    public void afterDeal(long deal) {
      action.accept(deal);
    }
  }

  @TestConfiguration
  static class Config {
    @Bean
    @Primary
    MutableClock contractEClock() {
      return new MutableClock(BASE);
    }

    @Bean
    @Primary
    CommissionCalcMt5Fake contractEMt5(Clock clock) {
      return new CommissionCalcMt5Fake(clock);
    }

    @Bean
    Hook contractEHook() {
      return new Hook();
    }
  }

  static long next() {
    return SEQ.incrementAndGet();
  }

  final List<String> mySymbols = new ArrayList<>();
  Instant now;
  World w;

  @BeforeEach
  void setUpWorld() {
    jdbc.update("DELETE FROM clock_sample");
    hook.action = d -> {};
    mt5.reset();
    now = BASE.plus(Duration.ofDays(DAY.incrementAndGet()));
    clock.set(now);
    w = new World();
    fixture.cursorAt(now.minus(Duration.ofMinutes(30)));
  }

  @AfterEach
  void tearDown() {
    hook.action = d -> {};
    jdbc.update("DELETE FROM clock_sample");
    for (String s : mySymbols) jdbc.update("DELETE FROM mt_symbol WHERE symbol = ?", s);
  }

  long newCustomer() {
    String email = "calcE" + next() + "@example.test";
    return customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "算佣契约", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 20, 2, 0)));
  }

  long newIb(long customer, Long parent) {
    int level = parent == null ? 1 : jdbc.queryForObject("SELECT level FROM ib_node WHERE id = ?", Integer.class, parent) + 1;
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (?, ?, ?, NULL, 'ACTIVE', ?, ?)",
        customer, parent, level, FROM, FROM);
    long id = jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id = ?", Long.class, customer);
    jdbc.update("INSERT INTO ib_parent_log (ib_id, parent_ib_id, effective_from_mt5_utc, effective_to_mt5_utc, source, created_at) VALUES (?, ?, NULL, NULL, 'CONTRACT-E', ?)",
        id, parent, FROM);
    return id;
  }

  String newSymbol(String prefix, String folder) {
    String s = prefix + (next() % 100_000_000L);
    jdbc.update("INSERT INTO mt_symbol (symbol, description, path, digits, synced_at) VALUES (?, ?, ?, 5, ?)", s, "契约 E", folder + "\\" + s, FROM);
    mySymbols.add(s);
    return s;
  }

  /** 见类注释的那一套 */
  final class World {
    final String group = "real\\cE" + next();
    final String eur = newSymbol("EU", "Forex\\Major");
    final String gbp = newSymbol("GB", "Forex\\Major");
    final long aCust = newCustomer();
    final long a = newIb(aCust, null);
    final long cCust;
    final long b = newIb(newCustomer(), a);
    final long c;
    final long d = newIb(newCustomer(), a);
    final long plan;
    final long chainC;
    final long chainB;
    final long chainD;
    final long budi = next();
    final long cOwn = next();
    final long aOwn = next();
    final long sari = next();

    World() {
      cCust = newCustomer();
      c = newIb(cCust, b);
      String name = "契约E-" + next();
      jdbc.update("INSERT INTO rebate_plan (name, status, created_by, created_at, updated_at) VALUES (?, 'ACTIVE', 1, ?, ?)", name, FROM, FROM);
      plan = jdbc.queryForObject("SELECT id FROM rebate_plan WHERE name = ?", Long.class, name);
      jdbc.update("INSERT INTO plan_version (plan_id, version_no, status, content_json, effective_from_mt5_utc, effective_from_server, effective_from_offset, created_by, created_at, updated_at)"
          + " VALUES (?, 1, 'ACTIVE', JSON_OBJECT(), ?, ?, 2, 1, ?, ?)", plan, FROM, FROM.plusHours(2), FROM, FROM);
      long pv = jdbc.queryForObject("SELECT id FROM plan_version WHERE plan_id = ? AND version_no = 1", Long.class, plan);
      jdbc.update("INSERT INTO plan_rule (plan_version_id, group_name, symbol_group, symbol, cap_per_lot) VALUES (?, ?, 'Forex\\\\Major', '', 10.00), (?, ?, '', ?, 10.00)",
          pv, group, pv, group, gbp);
      chainC = chain(c, List.of(a, b, c), Map.of(a, "1.00", b, "3.00", c, "6.00"), Map.of(a, "1.00", b, "2.75", c, "6.25"));
      chainB = chain(b, List.of(a, b), Map.of(a, "1.00", b, "9.00"), Map.of(a, "1.00", b, "9.00"));
      chainD = chain(d, List.of(a, d), Map.of(a, "1.00", d, "7.00"), Map.of(a, "1.00", d, "7.00"));
      for (long ib : List.of(a, b, c, d)) {
        jdbc.update("INSERT INTO ib_plan_binding (ib_id, plan_id, effective_from_mt5_utc, effective_from_server, effective_from_offset, source, created_at)"
            + " VALUES (?, ?, ?, ?, 2, 'CONTRACT-E', ?)", ib, plan, FROM, FROM.plusHours(2), FROM);
      }
      fixture.account(budi, newCustomer(), c, group);
      fixture.account(cOwn, cCust, b, group);
      fixture.account(aOwn, aCust, null, group);
      fixture.account(sari, newCustomer(), null, group);
    }

    /** 一条链的生效版本（人员快照 + 两格额度），返回版本号 id */
    long chain(long bottom, List<Long> members, Map<Long, String> groupRates, Map<Long, String> gbpRates) {
      jdbc.update("INSERT INTO chain_quota_version (bottom_ib_id, version_no, status, origin, plan_id, content_json, effective_from_mt5_utc, effective_from_server,"
          + " effective_from_offset, created_by, created_at, updated_at) VALUES (?, 1, 'ACTIVE', 'QUOTA', ?, JSON_OBJECT(), ?, ?, 2, 1, ?, ?)", bottom, plan, FROM,
          FROM.plusHours(2), FROM, FROM);
      long v = jdbc.queryForObject("SELECT id FROM chain_quota_version WHERE bottom_ib_id = ? AND version_no = 1", Long.class, bottom);
      for (int i = 0; i < members.size(); i++) {
        jdbc.update("INSERT INTO chain_quota_member (chain_version_id, ib_id, layer) VALUES (?, ?, ?)", v, members.get(i), i + 1);
        long ib = members.get(i);
        jdbc.update("INSERT INTO chain_quota (chain_version_id, group_name, symbol_group, symbol, ib_id, rate_per_lot) VALUES (?, ?, 'Forex\\\\Major', '', ?, ?)", v, group, ib,
            new BigDecimal(groupRates.get(ib)));
        jdbc.update("INSERT INTO chain_quota (chain_version_id, group_name, symbol_group, symbol, ib_id, rate_per_lot) VALUES (?, ?, '', ?, ?, ?)", v, group, gbp, ib,
            new BigDecimal(gbpRates.get(ib)));
      }
      return v;
    }
  }

  // ------------------------------------------------------------------ 成交

  /** MT5 里新一笔成交（deal 号新的），返回它 */
  CommissionCalcMt5Fake.Deal deal(long login, Instant time, int action, int entry, String symbol, long volume, long volumeClosed) {
    CommissionCalcMt5Fake.Deal d = new CommissionCalcMt5Fake.Deal(next(), login, time, action, entry, symbol, volume, volumeClosed);
    mt5.add(d);
    return d;
  }

  /** 平仓（OUT，卖）volume 原值 */
  CommissionCalcMt5Fake.Deal out(long login, Instant time, String symbol, long volume) {
    return deal(login, time, 1, 1, symbol, volume, volume);
  }

  /** 这笔的明细，压成"IB=金额"，按 IB 编号从小到大 */
  List<String> amounts(long deal) {
    return ops.itemsOf(deal).stream().map(i -> i.ibId() + "=" + i.amount().toPlainString()).toList();
  }

  static String is(long ib, String amount) {
    return ib + "=" + amount;
  }

  /** 每条明细的共同字段：成交号、登录号、待结算、服务器日、两位小数 */
  void checkItems(CommissionCalcMt5Fake.Deal d, Long chainVersionId) {
    for (Item i : ops.itemsOf(d.deal())) {
      assertThat(i.deal()).isEqualTo(d.deal());
      assertThat(i.login()).isEqualTo(d.login());
      assertThat(i.status()).isEqualTo(CommissionCalcOps.ITEM_PENDING);
      assertThat(i.serverDay()).isEqualTo(ServerTime.serverDay(d.time()));
      assertThat(i.chainVersionId()).isEqualTo(chainVersionId);
      assertThat(i.amount().scale()).isEqualTo(2);
    }
  }

  /** 插一条时钟样本（偏差 skewMs），按写入先后算"最近" */
  void clockSample(long skewMs) {
    jdbc.update("INSERT INTO clock_sample (sampled_at_utc, mt5_server_time, mt5_tz_minutes, rtt_ms, skew_ms) VALUES (?, ?, 120, 10, ?)",
        LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), ServerTime.toWall(clock.instant()).withNano(0), skewMs);
  }
}
