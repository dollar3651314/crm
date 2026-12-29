package app.crm.rebate.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.admin.api.AdminContext;
import app.crm.common.error.BizException;
import app.crm.common.time.ServerTime;
import app.crm.home.api.TodoItem;
import app.crm.home.api.TodoSource;
import app.crm.mtsync.api.MtAlerts;
import app.crm.mtsync.api.MtDirectory;
import app.crm.mtsync.api.MtSync;
import app.crm.rebate.api.CommissionCalcOps.DealState;
import app.crm.rebate.api.CommissionCalcOps.Outcome;
import app.crm.rebate.internal.CommissionRecalc;
import java.math.BigDecimal;
import java.sql.Date;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * 第 5 批 B5-5 算佣边界（任务书 -5 B5-5；W⑧-1）。造数沿用契约 E 的那一套（{@link CommissionCalcContractSupport}，原样不改），
 * MT5 目录换成本类的假目录（组、账号可改；品种原样回库里现有的，免得同步把别的用例的品种标成已删除）。
 *
 * <p>隔离（B151 / B201 的做法）：每个用例前后清掉带 open_key 的提醒（本块的提醒）和 REBATE_ALERT 的发件箱、本类加的提醒收件人、本类加的组；
 * 夏令时用例先清自己那天的 dst_hour_query。时间一律用可设定时钟。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b55-edges"})
@ActiveProfiles("test")
@Import({CommissionCalcContractSupport.Config.class, CommissionEdgesTest.DirConfig.class})
@app.crm.arch.RestoresSharedRows({"mt_group", "mt_symbol"})
class CommissionEdgesTest extends CommissionCalcContractSupport {
  static final String TO = "norule-b55@example.test";

  /** 假 MT5 目录 */
  static final class FakeDir implements MtDirectory {
    final List<String> extraGroups = new ArrayList<>();
    final List<Account> accounts = new ArrayList<>();
    volatile JdbcTemplate jdbc;

    @Override
    public synchronized List<Group> groups() {
      List<Group> out = new ArrayList<>();
      for (String g : jdbc.queryForList("SELECT name FROM mt_group", String.class)) out.add(new Group(g, "USD"));
      for (String g : extraGroups) if (out.stream().noneMatch(x -> x.name().equals(g))) out.add(new Group(g, "USD"));
      return out;
    }

    @Override
    public List<Symbol> symbols() {
      return jdbc.query("SELECT symbol, description, path, digits FROM mt_symbol WHERE deleted_at IS NULL",
          (rs, i) -> new Symbol(rs.getString(1), rs.getString(2), rs.getString(3), rs.getObject(4, Integer.class)));
    }

    @Override
    public synchronized List<Account> accounts() {
      // crm-mt5-sync-guard#1：MT5 给的是全部账号——用例放进来的以外，库里现有的照原样给（不变），否则别的类留下的账号会被当成"MT5 里找不到"
      List<Account> out = new ArrayList<>(accounts);
      java.util.Set<Long> mine = new java.util.HashSet<>();
      for (Account a : accounts) mine.add(a.login());
      jdbc.query("SELECT login, group_name, leverage, balance, credit, opened_at FROM mt_account", rs -> {
        if (!mine.contains(rs.getLong(1))) out.add(new Account(rs.getLong(1), rs.getString(2), rs.getObject(3, Integer.class), rs.getBigDecimal(4),
            rs.getBigDecimal(5), rs.getObject(6, LocalDateTime.class)));
      });
      return out;
    }

    synchronized void put(long login, String group) {
      accounts.removeIf(a -> a.login() == login);
      accounts.add(new Account(login, group, 100, BigDecimal.ZERO, BigDecimal.ZERO, LocalDateTime.of(2026, 12, 1, 0, 0)));
    }
  }

  @TestConfiguration
  static class DirConfig {
    @Bean
    @Primary
    FakeDir b55Dir() {
      return new FakeDir();
    }
  }

  @Autowired
  FakeDir dir;
  @Autowired
  MtSync sync;
  @Autowired
  MtAlerts alerts;
  @Autowired
  CommissionRecalc recalc;
  @Autowired
  List<TodoSource> todos;
  @Autowired
  Environment env;

  final List<String> myGroups = new ArrayList<>();

  @BeforeEach
  void isolate() {
    dir.jdbc = jdbc;
    dir.extraGroups.clear();
    dir.accounts.clear();
    clearMine();
    jdbc.update("INSERT INTO alert_recipient (category, email, created_at) VALUES ('NORULE', ?, ?)", TO, LocalDateTime.of(2026, 12, 1, 0, 0));
  }

  @AfterEach
  void cleanMine() {
    clearMine();
    for (String g : myGroups) jdbc.update("DELETE FROM mt_group WHERE name = ?", g);
  }

  private void clearMine() {
    jdbc.update("DELETE FROM mt_alert WHERE open_key IS NOT NULL");
    jdbc.update("DELETE FROM mail_outbox WHERE kind = 'REBATE_ALERT'");
    jdbc.update("DELETE FROM alert_recipient WHERE email = ?", TO);
  }

  String newGroup(String prefix) {
    String g = prefix + next();
    myGroups.add(g);
    return g;
  }

  long mails() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'REBATE_ALERT' AND to_addr = ?", Long.class, TO);
  }

  long openAlerts(String key) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE open_key = ? AND status = 'OPEN'", Long.class, key);
  }

  long openAll() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE status = 'OPEN'", Long.class);
  }

  /** 首页待办里"MT5 提醒 N 条待处理"那一条（运营有 MT-03） */
  String mtTodo() {
    AdminContext ops = new AdminContext(1, "运营", "op@example.test", "op", Set.of("MT-03"), "127.0.0.1", "h", false);
    for (TodoSource s : todos) {
      if (!s.source().equals("MT_ALERT")) continue;
      List<TodoItem> items = s.items(ops);
      return items.isEmpty() ? "" : items.get(0).titleZh();
    }
    throw new AssertionError("没有 MT_ALERT 待办来源");
  }

  LocalDateTime utc(Instant t) {
    return LocalDateTime.ofInstant(t, ZoneOffset.UTC);
  }

  void configure(String group) {
    long pv = jdbc.queryForObject("SELECT id FROM plan_version WHERE plan_id = ? AND version_no = 1", Long.class, w.plan);
    jdbc.update("INSERT INTO plan_rule (plan_version_id, group_name, symbol_group, symbol, cap_per_lot) VALUES (?, ?, 'Forex\\\\Major', '', 10.00)", pv, group);
  }

  // ------------------------------------------------------------------ W⑧-1 主路径

  @Test
  @DisplayName("AC-08-01 W⑧-1 主路径：模拟器新增用户组 → 同步发现 → 变更记录 1 行、中级提醒「新增用户组·未配返佣」、首页待办 +1、提醒邮箱 1 封 → 配好方案、点已处理 → 待办 −1；再同步不重复提醒")
  void newGroupMainPath() {
    dir.extraGroups.add(w.group);
    myGroups.add(w.group);
    assertThat(sync.sync("MANUAL").result()).isEqualTo("OK"); // 先让镜像里有组（不是第一次建档）
    long open0 = openAll();
    String pro = newGroup("real\\pro");
    dir.extraGroups.add(pro);

    assertThat(sync.sync("SCHEDULE").result()).isEqualTo("OK");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_group WHERE name = ?", Long.class, pro)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_change WHERE kind = 'GROUP' AND field = 'new_group' AND after_value = ?", Long.class, pro)).isEqualTo(1);
    Map<String, Object> a = jdbc.queryForMap("SELECT id, level, category, title_zh, mailed_at FROM mt_alert WHERE open_key = ? AND status = 'OPEN'", "NEWGROUP:" + pro);
    assertThat(a.get("level")).isEqualTo("MEDIUM");
    assertThat(a.get("category")).isEqualTo("NORULE");
    assertThat((String) a.get("title_zh")).startsWith("新增用户组·未配返佣");
    assertThat(a.get("mailed_at")).as("这一类这一小时第一条：立即发").isNotNull();
    assertThat(openAll()).isEqualTo(open0 + 1);
    assertThat(mtTodo()).contains("MT5 提醒 " + (open0 + 1) + " 条待处理");
    assertThat(mails()).isEqualTo(1);

    // 下一轮同步：组已经在镜像里，不再提醒、不再发信
    assertThat(sync.sync("SCHEDULE").result()).isEqualTo("OK");
    assertThat(openAlerts("NEWGROUP:" + pro)).isEqualTo(1);
    assertThat(mails()).isEqualTo(1);

    // 运营去方案配好、点"已处理"（MT5 › 提醒 的 ack 接口改的就是这一列）→ 待办 −1
    configure(pro);
    jdbc.update("UPDATE mt_alert SET status = 'ACK', ack_by = 1, ack_at = ? WHERE id = ?", utc(clock.instant()), a.get("id"));
    assertThat(openAll()).isEqualTo(open0);

    // 已经配好的新组：变更记录照写，不提醒
    String vip = newGroup("real\\vip");
    configure(vip);
    dir.extraGroups.add(vip);
    assertThat(sync.sync("SCHEDULE").result()).isEqualTo("OK");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_change WHERE kind = 'GROUP' AND field = 'new_group' AND after_value = ?", Long.class, vip)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE open_key = ?", Long.class, "NEWGROUP:" + vip)).isZero();
  }

  @Test
  @DisplayName("R-08-05 中级提醒同一类 1 小时一封：第二条不立即发，满 1 小时汇总任务补发一封；同一件事还开着不再写第二条")
  void mediumMergedHourly() {
    assertThat(alerts.raise(new MtAlerts.Alert(MtAlerts.Level.MEDIUM, "NORULE", "T:1:" + next(), "一", "one", "b", "b"))).isTrue();
    String k2 = "T:2:" + next();
    assertThat(alerts.raise(new MtAlerts.Alert(MtAlerts.Level.MEDIUM, "NORULE", k2, "二", "two", "b", "b"))).isTrue();
    assertThat(alerts.raise(new MtAlerts.Alert(MtAlerts.Level.MEDIUM, "NORULE", k2, "二again", "two", "b", "b"))).as("同一件事还开着").isFalse();
    assertThat(mails()).isEqualTo(1);
    assertThat(digest()).as("不到 1 小时不汇总").isZero();
    clock.set(clock.instant().plus(Duration.ofMinutes(61)));
    assertThat(digest()).isEqualTo(1);
    assertThat(mails()).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT body FROM mail_outbox WHERE kind = 'REBATE_ALERT' AND to_addr = ? ORDER BY id DESC LIMIT 1", String.class, TO)).contains("二");
    assertThat(digest()).as("汇总过的不再发").isZero();
    // 高级的立即发，不受合并影响
    alerts.raise(new MtAlerts.Alert(MtAlerts.Level.HIGH, "CALC", "T:3:" + next(), "三", "three", "b", "b"));
    assertThat(mails()).isEqualTo(3);
  }

  int digest() {
    try {
      Object bean = applicationContext().getBean(Class.forName("app.crm.mtsync.internal.KeyedAlerts"));
      var m = bean.getClass().getDeclaredMethod("mailDigests");
      m.setAccessible(true);
      return (Integer) m.invoke(bean);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  @Autowired
  org.springframework.context.ApplicationContext ctx;

  org.springframework.context.ApplicationContext applicationContext() {
    return ctx;
  }

  // ------------------------------------------------------------------ 改组（B183）

  @Test
  @DisplayName("AC-08-52、AC-08-59、AC-38-12、AC-15-08：10:12 发现改进没配返佣的组、10:27 发现改回 → 组变更段 3 段；10:11:59 按旧组 6/3/1，10:12:00 和 10:15 按新组各 3 条 0.00「未配返佣」（待办只一条），10:30 按旧组 6/3/1")
  void regroupSegments() {
    Instant t0 = now.truncatedTo(java.time.temporal.ChronoUnit.HOURS); // 10:00Z
    String pro = newGroup("real\\pro");
    dir.extraGroups.add(w.group);
    myGroups.add(w.group);
    dir.put(w.budi, w.group);
    clock.set(t0);
    sync.sync("MANUAL");
    clock.set(t0.plus(Duration.ofMinutes(12)));
    dir.put(w.budi, pro);
    sync.sync("SCHEDULE");
    assertThat(jdbc.queryForObject("SELECT group_name FROM mt_account WHERE login = ?", String.class, w.budi)).isEqualTo(pro);
    assertThat(openAlerts("MOVED:" + w.budi + ":" + pro)).as("客户被移进没配返佣的组").isEqualTo(1);
    long mailsAfterMove = mails();
    assertThat(mailsAfterMove).isEqualTo(1);
    clock.set(t0.plus(Duration.ofMinutes(27)));
    dir.put(w.budi, w.group);
    sync.sync("SCHEDULE");

    List<Map<String, Object>> segs = jdbc.queryForList("SELECT old_group, new_group, effective_from_mt5_utc, effective_to_mt5_utc FROM account_group_log WHERE login = ? ORDER BY id",
        w.budi);
    assertThat(segs).hasSize(3);
    assertThat(segs.get(0).get("new_group")).isEqualTo(w.group);
    assertThat(segs.get(0).get("effective_from_mt5_utc")).isNull();
    assertThat(segs.get(0).get("effective_to_mt5_utc")).isEqualTo(utc(t0.plus(Duration.ofMinutes(12))));
    assertThat(segs.get(1).get("new_group")).isEqualTo(pro);
    assertThat(segs.get(1).get("effective_from_mt5_utc")).isEqualTo(utc(t0.plus(Duration.ofMinutes(12))));
    assertThat(segs.get(1).get("effective_to_mt5_utc")).isEqualTo(utc(t0.plus(Duration.ofMinutes(27))));
    assertThat(segs.get(2).get("old_group")).isEqualTo(pro);
    assertThat(segs.get(2).get("effective_from_mt5_utc")).isEqualTo(utc(t0.plus(Duration.ofMinutes(27))));
    assertThat(segs.get(2).get("effective_to_mt5_utc")).isNull();

    var before = out(w.budi, t0.plus(Duration.ofSeconds(11 * 60 + 59)), w.eur, 10_000);
    var at = out(w.budi, t0.plus(Duration.ofMinutes(12)), w.eur, 10_000);
    var mid = out(w.budi, t0.plus(Duration.ofMinutes(15)), w.eur, 10_000);
    var back = out(w.budi, t0.plus(Duration.ofMinutes(30)), w.eur, 10_000);
    fixture.cursorAt(t0);
    clock.set(t0.plus(Duration.ofMinutes(40)));
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    assertThat(amounts(before.deal())).containsExactlyInAnyOrder(is(w.a, "1.00"), is(w.b, "3.00"), is(w.c, "6.00"));
    assertThat(amounts(at.deal())).containsExactlyInAnyOrder(is(w.a, "0.00"), is(w.b, "0.00"), is(w.c, "0.00"));
    assertThat(amounts(mid.deal())).containsExactlyInAnyOrder(is(w.a, "0.00"), is(w.b, "0.00"), is(w.c, "0.00"));
    assertThat(amounts(back.deal())).containsExactlyInAnyOrder(is(w.a, "1.00"), is(w.b, "3.00"), is(w.c, "6.00"));
    assertThat(jdbc.queryForList("SELECT DISTINCT reason FROM commission_item WHERE deal IN (?, ?)", String.class, at.deal(), mid.deal())).containsExactly("UNCONFIGURED");
    assertThat(jdbc.queryForList("SELECT DISTINCT group_name FROM commission_item WHERE deal IN (?, ?)", String.class, at.deal(), mid.deal())).containsExactly(pro);
    // 待办只一条（以 C 为链底 × 这一格），两笔成交
    assertThat(openAlerts("CELL:" + w.c + ":" + pro + ":Forex\\Major:")).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE open_key LIKE 'CELL:%'", Long.class)).isEqualTo(1);
    // 同一类 1 小时内已经发过（10:12 那封）：这条等汇总
    assertThat(mails()).isEqualTo(mailsAfterMove);
    // 重跑一天的计算结果不变（AC-38-12）：再补拉一遍，不多一条
    assertThat(ops.pull(t0, t0.plus(Duration.ofMinutes(38))).outcome()).isEqualTo(Outcome.DONE);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM commission_item WHERE deal IN (?, ?, ?, ?)", Long.class, before.deal(), at.deal(), mid.deal(), back.deal()))
        .isEqualTo(12);
  }

  @Test
  @DisplayName("AC-03-07：开户的组没配返佣 → 提醒（账号照常开）；开户落快照就写第一段组变更段（不设起点，T-13）")
  void openInUnconfiguredGroup() {
    String x = newGroup("real\\x");
    long login = next();
    sync.upsertLocalAccount(login, newCustomer(), null, x, 100, utc(clock.instant()));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_account WHERE login = ?", Long.class, login)).isEqualTo(1);
    assertThat(openAlerts("OPENGROUP:" + login)).isEqualTo(1);
    Map<String, Object> seg = jdbc.queryForMap("SELECT new_group, effective_from_mt5_utc, effective_to_mt5_utc FROM account_group_log WHERE login = ?", login);
    assertThat(seg.get("new_group")).isEqualTo(x);
    assertThat(seg.get("effective_from_mt5_utc")).isNull();
    assertThat(seg.get("effective_to_mt5_utc")).isNull();
    // 配了的组不提醒
    long login2 = next();
    sync.upsertLocalAccount(login2, newCustomer(), null, w.group, 100, utc(clock.instant()));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE open_key = ?", Long.class, "OPENGROUP:" + login2)).isZero();
  }

  @Test
  @DisplayName("B183：账号没有组变更段 → 不再退回账号快照的组，成交标「跳过·数据不完整」、不写明细、高级提醒立即发信")
  void noSegmentIsIncomplete() {
    jdbc.update("DELETE FROM account_group_log WHERE login = ?", w.budi);
    var d = out(w.budi, now.minusSeconds(240), w.eur, 10_000);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    assertThat(ops.stateOf(d.deal())).contains(DealState.SKIPPED_INCOMPLETE);
    assertThat(ops.itemsOf(d.deal())).isEmpty();
    assertThat(jdbc.queryForObject("SELECT level FROM mt_alert WHERE open_key = ? AND status = 'OPEN'", String.class, "INCOMPLETE:" + w.budi)).isEqualTo("HIGH");
    assertThat(mails()).isEqualTo(1);
  }

  @Test
  @DisplayName("AC-11-07、AC-09-64：格子没配 → 链上每人 0.00「未配返佣」；同一链 × 格子两笔只一条待办、只发一封信")
  void unconfiguredCellOnce() {
    String metals = newSymbol("XA", "Metals");
    var d1 = out(w.budi, now.minusSeconds(300), metals, 10_000);
    var d2 = out(w.budi, now.minusSeconds(240), metals, 10_000);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    assertThat(amounts(d1.deal())).containsExactlyInAnyOrder(is(w.a, "0.00"), is(w.b, "0.00"), is(w.c, "0.00"));
    assertThat(amounts(d2.deal())).containsExactlyInAnyOrder(is(w.a, "0.00"), is(w.b, "0.00"), is(w.c, "0.00"));
    assertThat(openAlerts("CELL:" + w.c + ":" + w.group + ":Metals:")).isEqualTo(1);
    assertThat(mails()).isEqualTo(1);
  }

  // ------------------------------------------------------------------ 重新计算（R-11-19、B191）

  /** C 下面一个 IB h、h 名下的账号；h 没有链路额度版本，上级段删掉 → 定不出链上有谁 */
  record Broken(long h, long login) {}

  Broken broken() {
    long h = newIb(newCustomer(), w.c);
    jdbc.update("DELETE FROM ib_parent_log WHERE ib_id = ?", h);
    long login = next();
    fixture.account(login, newCustomer(), h, w.group);
    return new Broken(h, login);
  }

  void repair(Broken x) {
    jdbc.update("INSERT INTO ib_parent_log (ib_id, parent_ib_id, effective_from_mt5_utc, effective_to_mt5_utc, source, created_at) VALUES (?, ?, NULL, NULL, 'B55', ?)",
        x.h(), w.c, FROM);
    jdbc.update("INSERT INTO ib_plan_binding (ib_id, plan_id, effective_from_mt5_utc, effective_from_server, effective_from_offset, source, created_at)"
        + " VALUES (?, ?, ?, ?, 2, 'B55', ?)", x.h(), w.plan, FROM, FROM.plusHours(2), FROM);
    w.chain(x.h(), List.of(w.a, w.b, w.c, x.h()), Map.of(w.a, "1.00", w.b, "3.00", w.c, "4.00", x.h(), "2.00"),
        Map.of(w.a, "1.00", w.b, "3.00", w.c, "4.00", x.h(), "2.00"));
  }

  AdminContext op() {
    return new AdminContext(7, "运营 O1", "o1@example.test", "op", Set.of("FY-05", "FY-07"), "127.0.0.1", "h", false);
  }

  @Test
  @DisplayName("跳过列表翻页：按 deal 号倒序，游标 = 上一页最后一个 deal 号，两页不重不漏；游标不合法 400 BAD_PAGE")
  void skippedPaging() {
    Broken x = broken();
    List<Long> deals = new java.util.ArrayList<>();
    for (int i = 0; i < 11; i++) deals.add(out(x.login(), now.minusSeconds(300 - i), w.eur, 10_000).deal());
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    var p1 = recalc.skipped(x.login(), 10, null);
    assertThat(p1.total()).isEqualTo(11);
    assertThat(p1.items()).hasSize(10);
    assertThat(p1.next()).isNotNull();
    var p2 = recalc.skipped(x.login(), 10, p1.next());
    assertThat(p2.items()).hasSize(1);
    assertThat(p2.next()).isNull();
    List<Object> seen = new java.util.ArrayList<>();
    p1.items().forEach(m -> seen.add(m.get("deal")));
    p2.items().forEach(m -> seen.add(m.get("deal")));
    assertThat(seen).containsExactlyElementsOf(deals.reversed());
    assertThatThrownBy(() -> recalc.skipped(x.login(), 10, "1797_5")).isInstanceOf(BizException.class)
        .satisfies(e -> assertThat(((BizException) e).code()).isEqualTo("BAD_PAGE"));
  }

  @Test
  @DisplayName("AC-11-64：数据不完整 → 跳过、高级提醒；不写原因 / 不确认不让算；修好后重新计算 → 链上明细进点的那天的日结单、审计一条；再点 409 不报成功（B191）")
  void recalcMainPath() {
    Broken x = broken();
    var d = out(x.login(), now.minusSeconds(240), w.eur, 10_000);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    assertThat(ops.stateOf(d.deal())).contains(DealState.SKIPPED_INCOMPLETE);
    assertThat(openAlerts("INCOMPLETE:" + x.login())).isEqualTo(1);
    var list = recalc.skipped(x.login(), 10, null);
    assertThat(list.total()).isEqualTo(1);
    assertThat(list.items().get(0)).containsEntry("deal", d.deal()).containsEntry("lots", "1");

    // 数据还没修：还是不完整（409，不报成功），状态不变
    assertThatThrownBy(() -> recalc.recalc(op(), d.deal(), "试一下", true)).isInstanceOf(BizException.class).hasMessageContaining("还是不完整");
    assertThat(ops.stateOf(d.deal())).contains(DealState.SKIPPED_INCOMPLETE);

    repair(x);
    // 隔离：成交那天的日闸用迁移账号清掉（运行账号没有 DELETE；本机复用的库里可能留着以前跑出来的"已结"），让它是开放的——
    // 这样"进点的那天"才测得出来（按日闸会进成交那天）
    try (var c = LockWaits.connect(env); var ps = c.prepareStatement("DELETE FROM day_gate WHERE server_day = ?")) {
      ps.setDate(1, Date.valueOf(ServerTime.serverDay(d.time())));
      ps.executeUpdate();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
    clock.set(clock.instant().plus(Duration.ofDays(2)));
    LocalDate today = ServerTime.serverDay(clock.instant());
    assertThatThrownBy(() -> recalc.recalc(op(), d.deal(), "", true)).isInstanceOf(BizException.class).hasMessageContaining("原因");
    assertThatThrownBy(() -> recalc.recalc(op(), d.deal(), "补了上级段", false)).isInstanceOf(BizException.class).hasMessageContaining("二次确认");
    assertThat(ops.itemsOf(d.deal())).isEmpty();
    long audits = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'deal_calc' AND object_id = ?", Long.class, String.valueOf(d.deal()));

    Map<String, Object> r = recalc.recalc(op(), d.deal(), "补了上级段和链路额度", true);
    assertThat(r).containsEntry("result", "DONE").containsEntry("items", 4);
    assertThat(amounts(d.deal())).containsExactlyInAnyOrder(is(w.a, "1.00"), is(w.b, "3.00"), is(w.c, "4.00"), is(x.h(), "2.00"));
    assertThat(jdbc.queryForList("SELECT DISTINCT settle_day FROM commission_item WHERE deal = ?", LocalDate.class, d.deal())).containsExactly(today);
    assertThat(jdbc.queryForList("SELECT DISTINCT server_day FROM commission_item WHERE deal = ?", LocalDate.class, d.deal()))
        .containsExactly(ServerTime.serverDay(d.time()));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'deal_calc' AND object_id = ? AND high_risk = 1 AND reason = ?", Long.class,
        String.valueOf(d.deal()), "补了上级段和链路额度")).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'deal_calc' AND object_id = ?", Long.class, String.valueOf(d.deal())))
        .isEqualTo(audits + 1);
    assertThat(recalc.skipped(x.login(), 10, null).total()).isZero();

    // 再点：已经不是跳过的了 → 409，不重复写明细
    assertThatThrownBy(() -> recalc.recalc(op(), d.deal(), "再点一次", true)).isInstanceOf(BizException.class)
        .satisfies(e -> assertThat(((BizException) e).code()).isEqualTo("NOT_SKIPPED"));
    assertThat(ops.itemsOf(d.deal())).hasSize(4);
    // 时钟告警暂停算佣时不算（B147）
    Broken y = broken();
    var d2 = out(y.login(), clock.instant().minusSeconds(240), w.eur, 10_000);
    fixture.cursorAt(clock.instant().minus(Duration.ofMinutes(30)));
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    repair(y);
    clockSample(120_000);
    assertThatThrownBy(() -> recalc.recalc(op(), d2.deal(), "补好了", true)).isInstanceOf(BizException.class)
        .satisfies(e -> assertThat(((BizException) e).code()).isEqualTo("CALC_PAUSED"));
    assertThat(ops.stateOf(d2.deal())).contains(DealState.SKIPPED_INCOMPLETE);
  }

  @Test
  @DisplayName("只能一个：同一笔「重新计算」两人同时点 → 只一组明细，后到的等先到的提交后回 409 NOT_SKIPPED（真并发，轮询 data_lock_waits）")
  void recalcConcurrent() throws Exception {
    Broken x = broken();
    var d = out(x.login(), now.minusSeconds(240), w.eur, 10_000);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    repair(x);
    CountDownLatch inside = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicBoolean first = new AtomicBoolean(true);
    hook.action = deal -> {
      if (deal == d.deal() && first.getAndSet(false)) {
        inside.countDown();
        try {
          release.await(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    };
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<Map<String, Object>> one = pool.submit(() -> recalc.recalc(op(), d.deal(), "第一个人", true));
      assertThat(inside.await(20, TimeUnit.SECONDS)).isTrue();
      Future<Map<String, Object>> two = pool.submit(() -> recalc.recalc(op(), d.deal(), "第二个人", true));
      LockWaits.await(env, "deal_calc", 1, List.of(two));
      release.countDown();
      assertThat(one.get(20, TimeUnit.SECONDS)).containsEntry("result", "DONE");
      assertThatThrownBy(() -> two.get(20, TimeUnit.SECONDS)).hasCauseInstanceOf(BizException.class).hasMessageContaining("已经不是");
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
    assertThat(ops.itemsOf(d.deal())).hasSize(4);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'deal_calc' AND object_id = ?", Long.class, String.valueOf(d.deal())))
        .isEqualTo(1);
  }

  // ------------------------------------------------------------------ 夏令时分遍（B185）

  /** 2027-11-07 是 11 月第一个星期日：服务器 08:00～08:59 两遍，UTC 05:00～07:00 */
  static final LocalDate DST_END = LocalDate.of(2027, 11, 7);

  @Test
  @DisplayName("AC-34-01（T-10、T-12）：结束那天三笔（第一遍 08:30、第二遍 08:05 和 08:30）每 5 分钟一轮拉，成交副本 3 条、明细 9 条、时刻和偏移都对；手动补拉后仍 9 条")
  void dstEndHourPasses() {
    jdbc.update("DELETE FROM dst_hour_query WHERE server_day = ?", Date.valueOf(DST_END));
    Instant h = ServerTime.toUtc(DST_END.atTime(8, 0), ServerTime.Pass.FIRST);
    assertThat(h).isEqualTo(Instant.parse("2027-11-07T05:00:00Z"));
    Instant t1 = Instant.parse("2027-11-07T05:30:00Z");
    Instant t2 = Instant.parse("2027-11-07T06:05:00Z");
    Instant t3 = Instant.parse("2027-11-07T06:30:00Z");
    long[] deals = {next(), next(), next()};
    Instant[] at = {t1, t2, t3};
    boolean[] added = new boolean[3];
    fixture.cursorAt(Instant.parse("2027-11-07T04:40:00Z"));
    for (Instant c = Instant.parse("2027-11-07T04:50:00Z"); !c.isAfter(Instant.parse("2027-11-07T07:10:00Z")); c = c.plus(Duration.ofMinutes(5))) {
      clock.set(c);
      for (int i = 0; i < 3; i++) {
        if (!added[i] && !c.isBefore(at[i])) {
          mt5.add(new CommissionCalcMt5Fake.Deal(deals[i], w.budi, at[i], 1, 1, w.eur, 10_000, 10_000));
          added[i] = true;
        }
      }
      assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    }
    assertThat(ops.pull(ServerTime.dayStartUtc(DST_END), ServerTime.dayEndUtc(DST_END).minusSeconds(1)).outcome()).isEqualTo(Outcome.DONE);
    ops.runRound();
    List<Map<String, Object>> rows = jdbc.queryForList("SELECT deal, time_utc, server_offset, server_day, pass_basis FROM deal_copy WHERE deal IN (?, ?, ?) ORDER BY deal",
        deals[0], deals[1], deals[2]);
    assertThat(rows).hasSize(3);
    String[] basis = {"BEFORE_SWITCH", "AFTER_READING", "AFTER_READING"};
    int[] offset = {3, 2, 2};
    for (int i = 0; i < 3; i++) {
      assertThat(rows.get(i).get("time_utc")).as("deal " + i).isEqualTo(utc(at[i]));
      assertThat(((Number) rows.get(i).get("server_offset")).intValue()).as("deal " + i).isEqualTo(offset[i]);
      assertThat(rows.get(i).get("server_day").toString()).isEqualTo(DST_END.toString());
      assertThat(rows.get(i).get("pass_basis")).as("deal " + i).isEqualTo(basis[i]);
      assertThat(amounts(deals[i])).containsExactlyInAnyOrder(is(w.a, "1.00"), is(w.b, "3.00"), is(w.c, "6.00"));
    }
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE open_key LIKE 'DST%'", Long.class)).as("都判得出：不提醒").isZero();
  }

  @Test
  @DisplayName("10.4 第 5 条：之前没有整小时查询、两遍都已过去 → 第二遍按「推定」入库、高级提醒；读数和估计的 MT5 现在差 10 分钟以上 → 高级提醒、这一轮不入库")
  void dstPresumedAndBadReading() {
    LocalDate day = LocalDate.of(2028, 11, 5);
    jdbc.update("DELETE FROM dst_hour_query WHERE server_day = ?", Date.valueOf(day));
    Instant second = Instant.parse("2028-11-05T06:10:00Z");
    var late = out(w.budi, second, w.eur, 10_000);
    clock.set(Instant.parse("2028-11-05T06:40:00Z"));
    clockSample(11 * 60_000L);
    assertThatThrownBy(() -> ops.pull(Instant.parse("2028-11-05T06:00:00Z"), Instant.parse("2028-11-05T06:30:00Z"))).isInstanceOf(IllegalStateException.class);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM deal_copy WHERE deal = ?", Long.class, late.deal())).isZero();
    assertThat(jdbc.queryForObject("SELECT level FROM mt_alert WHERE open_key = ?", String.class, "DSTREAD:" + day)).isEqualTo("HIGH");

    jdbc.update("DELETE FROM clock_sample");
    assertThat(ops.pull(Instant.parse("2028-11-05T06:00:00Z"), Instant.parse("2028-11-05T06:30:00Z")).outcome()).isEqualTo(Outcome.DONE);
    Map<String, Object> r = jdbc.queryForMap("SELECT time_utc, server_offset, pass_basis, seen_after_mt5_utc FROM deal_copy WHERE deal = ?", late.deal());
    assertThat(r.get("time_utc")).isEqualTo(utc(second));
    assertThat(r.get("pass_basis")).isEqualTo("PRESUMED");
    assertThat(r.get("seen_after_mt5_utc")).isEqualTo(utc(clock.instant()));
    assertThat(jdbc.queryForObject("SELECT level FROM mt_alert WHERE open_key = ? AND status = 'OPEN'", String.class, "DSTPASS:" + day)).isEqualTo("HIGH");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM dst_hour_query WHERE server_day = ?", Long.class, Date.valueOf(day))).isEqualTo(1);
  }
}
