package app.crm.monitor.internal;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.admin.api.AdminContext;
import app.crm.common.error.ApiExceptionHandler;
import app.crm.common.error.BizException;
import app.crm.common.monitor.MonitorCounts;
import app.crm.common.time.EffectiveTime;
import app.crm.funds.api.FundsHealth;
import app.crm.mtsync.api.MtAlerts;
import app.crm.mtsync.api.MtGatewayClient;
import app.crm.notify.api.MailHealth;
import app.crm.payment.deposit.TopUpCallbackService;
import app.crm.rebate.api.RebateHealth;
import app.crm.testsupport.MutableClock;
import app.crm.testsupport.TestClockConfig;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;

/**
 * B6-7 运行监控连真库（技术方案 13.7、4.9）：每一项阈值两侧各一条（可设定时钟），断言真的收件人（发件箱 kind = MONITOR_ALERT 的 to_addr）和内容；
 * 恢复自动关；同一小时不重复、处理掉后下一个小时再提醒；两个实例同时判只一条。
 * 收件人：提醒邮箱 MT5 类 → OPS，PAYOUT 类 → FIN，SIG 类 → SIG（本类加、本类删）；SECURITY_ALERT_EMAILS 是测试配置里的 alert1、alert2。
 * 时间放在 2031 年，和别的用例的计数小时错开；前后清本类的提醒、发件箱、计数、加的提醒邮箱（B151）。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b67-monitor")
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class MonitorDbTest {
  static final Instant T0 = Instant.parse("2031-03-04T05:10:00Z");
  static final String OPS = "b67-ops@example.test";
  static final String FIN = "b67-fin@example.test";
  static final String SIG = "b67-sig@example.test";
  static final Set<String> SECURITY = Set.of("alert1@example.test", "alert2@example.test");
  /** crm-proto-gap-2 新 15：提醒邮箱"未配返佣的成交"那一类（{@code MtAlerts.raise} 发的信）只在用到的用例里加 */
  static final String NORULE_TO = "b67-norule-rmd@example.test";

  @Autowired MutableClock clock;
  @Autowired MonitorService service;
  @Autowired MonitorRules rules;
  @Autowired MonitorImpl impl;
  @Autowired MonitorCounts counts;
  @Autowired MtGatewayClient gateway;
  @Autowired RebateHealth rebate;
  @Autowired FundsHealth funds;
  @Autowired MailHealth mail;
  @Autowired EffectiveTime effective;
  @Autowired MtAlerts alerts;
  @Autowired TopUpCallbackService topup;
  @Autowired ApiExceptionHandler handler;
  @Autowired MailFailTodoSource mailTodo;
  @Autowired JdbcTemplate jdbc;
  @Autowired org.springframework.core.env.Environment env;
  @Autowired org.springframework.transaction.PlatformTransactionManager txm;

  LocalDateTime savedCursor;

  @BeforeEach
  void setUp() {
    clean();
    savedCursor = jdbc.queryForList("SELECT pulled_to_mt5_utc FROM pull_cursor WHERE stream = 'DEAL'", LocalDateTime.class).stream().findFirst().orElse(null);
    jdbc.update("INSERT INTO alert_recipient (category, email, created_at) VALUES ('MT5', ?, ?), ('PAYOUT', ?, ?), ('SIG', ?, ?)", OPS, LocalDateTime.of(2031, 1, 1, 0, 0),
        FIN, LocalDateTime.of(2031, 1, 1, 0, 0), SIG, LocalDateTime.of(2031, 1, 1, 0, 0));
    clock.set(T0);
    service.checkGateway(true, true);
  }

  @AfterEach
  void clean() {
    jdbc.update("DELETE FROM mt_alert WHERE category LIKE 'MON\\_%'");
    jdbc.update("DELETE FROM mail_outbox WHERE kind IN ('MONITOR_ALERT', 'B67_TEST')");
    counts.flush(); // 别的用例（登录限流等）攒在内存里的先写进库再一起删，免得漏到本类的用例里
    jdbc.update("DELETE FROM monitor_count");
    jdbc.update("DELETE FROM alert_recipient WHERE email IN (?, ?, ?)", OPS, FIN, SIG);
    jdbc.update("DELETE FROM alert_recipient WHERE email = ?", NORULE_TO); // crm-proto-gap-2 新 15 的用例加的
    jdbc.update("DELETE FROM mail_outbox WHERE kind = 'REBATE_ALERT' AND to_addr = ?", NORULE_TO);
    jdbc.update("DELETE FROM provider_callback WHERE event_id LIKE 'b67-sig-%'");
    jdbc.update("DELETE FROM clock_sample");
    if (savedCursor != null) {
      jdbc.update("UPDATE pull_cursor SET pulled_to_mt5_utc = ? WHERE stream = 'DEAL'", savedCursor);
      savedCursor = null;
    }
    clock.set(T0);
  }

  /** 这一类提醒（按 mt_alert.category） */
  List<Map<String, Object>> alertsOf(String type) {
    return jdbc.queryForList("SELECT level, status, ack_by, title_zh, body_zh, open_key FROM mt_alert WHERE category = ? ORDER BY id", type);
  }

  /** 发件箱里运行监控提醒的收件人（去重） */
  Set<String> recipients() {
    return new TreeSet<>(jdbc.queryForList("SELECT to_addr FROM mail_outbox WHERE kind = 'MONITOR_ALERT'", String.class));
  }

  long mails() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'MONITOR_ALERT'", Long.class);
  }

  List<String> subjects() {
    return jdbc.queryForList("SELECT DISTINCT subject FROM mail_outbox WHERE kind = 'MONITOR_ALERT' ORDER BY subject", String.class);
  }

  static Set<String> union(Set<String> a, String... more) {
    Set<String> s = new TreeSet<>(a);
    s.addAll(List.of(more));
    return s;
  }

  // ------------------------------------------------------------------ 网关

  @Test
  @DisplayName("网关断开：正好 2 分钟不提醒、2 分 1 秒高级提醒发运营（MT5 类）一封；连上自动关；同一小时再断记一条、不重发信；下个小时还断补发")
  void gateway() {
    service.checkGateway(true, false);
    clock.set(T0.plusSeconds(120));
    service.checkGateway(true, false);
    assertThat(alertsOf(MonitorService.T_GATEWAY)).as("正好 2 分钟不算").isEmpty();
    clock.set(T0.plusSeconds(121));
    service.checkGateway(true, false);
    assertThat(alertsOf(MonitorService.T_GATEWAY)).hasSize(1);
    assertThat(alertsOf(MonitorService.T_GATEWAY).get(0)).containsEntry("level", "HIGH").containsEntry("status", "OPEN").containsEntry("title_zh", "网关和 MT5 断开超过 2 分钟");
    assertThat(recipients()).as("只发运营提醒邮箱，不发财务、安全").containsExactly(OPS);
    assertThat(subjects()).containsExactly("【高级提醒】网关和 MT5 断开超过 2 分钟 / [High alert] Gateway / MT5 disconnected for over 2 minutes");
    assertThat(jdbc.queryForObject("SELECT body FROM mail_outbox WHERE kind = 'MONITOR_ALERT'", String.class)).contains("已经 2 分钟").contains("2031-03-04T05:10");
    clock.set(T0.plusSeconds(200));
    service.checkGateway(true, false);
    assertThat(mails()).as("还断着不重发").isEqualTo(1);

    service.checkGateway(true, true);
    assertThat(alertsOf(MonitorService.T_GATEWAY).get(0)).as("恢复就自动关（系统关，ack_by 空）").containsEntry("status", "ACK").containsEntry("ack_by", null);
    clock.set(T0.plusSeconds(300));
    service.checkGateway(true, false);
    clock.set(T0.plusSeconds(500));
    service.checkGateway(true, false);
    // #113 审查 🟡1：名额只闸邮件，提醒行照写
    assertThat(alertsOf(MonitorService.T_GATEWAY)).as("同一小时又断超过 2 分钟：提醒照写一条（后台看得到）").hasSize(2);
    assertThat(alertsOf(MonitorService.T_GATEWAY).get(1)).containsEntry("status", "OPEN");
    assertThat(mails()).as("这一小时的邮件名额用过了，不再发信").isEqualTo(1);
    clock.set(Instant.parse("2031-03-04T06:00:05Z"));
    service.checkGateway(true, false);
    assertThat(alertsOf(MonitorService.T_GATEWAY)).as("下个小时还断着：还是那一条待处理的，不多写").hasSize(2);
    assertThat(mails()).as("下个小时有新名额 → 补发一封").isEqualTo(2);
    service.checkGateway(true, false);
    assertThat(mails()).as("同一小时不再发").isEqualTo(2);
  }

  @Test
  @DisplayName("网关没配（地址或令牌空）：断多久都不提醒；测试配置下真实网关客户端就是没配，一轮跑完没有网关提醒")
  void gatewayNotConfigured() {
    service.checkGateway(false, false);
    clock.set(T0.plus(Duration.ofHours(1).plusMinutes(1)));
    service.checkGateway(false, false);
    assertThat(gateway.configured()).isFalse();
    service.runOnce();
    assertThat(alertsOf(MonitorService.T_GATEWAY)).isEmpty();
  }

  // ------------------------------------------------------------------ 成交同步

  @Test
  @DisplayName("成交同步：游标落后 10 分钟不提醒、10 分 1 秒高级提醒发运营；追上了自动关")
  void syncLag() {
    Instant mt5Now = effective.mt5Now();
    cursor(mt5Now.minusSeconds(600));
    service.checkSyncLag();
    assertThat(alertsOf(MonitorService.T_SYNC)).isEmpty();
    cursor(mt5Now.minusSeconds(601));
    service.checkSyncLag();
    assertThat(alertsOf(MonitorService.T_SYNC)).hasSize(1);
    assertThat(alertsOf(MonitorService.T_SYNC).get(0)).containsEntry("level", "HIGH").containsEntry("title_zh", "成交同步落后超过 10 分钟");
    assertThat((String) alertsOf(MonitorService.T_SYNC).get(0).get("body_zh")).contains("落后 10 分钟");
    assertThat(recipients()).containsExactly(OPS);
    cursor(mt5Now.minusSeconds(60));
    service.checkSyncLag();
    assertThat(alertsOf(MonitorService.T_SYNC).get(0)).containsEntry("status", "ACK");
  }

  void cursor(Instant at) {
    jdbc.update("INSERT INTO pull_cursor (stream, pulled_to_mt5_utc) VALUES ('DEAL', ?) ON DUPLICATE KEY UPDATE pulled_to_mt5_utc = VALUES(pulled_to_mt5_utc)",
        LocalDateTime.ofInstant(at, ZoneOffset.UTC));
  }

  // ------------------------------------------------------------------ 出金付款积压

  /** 只换"出金付款积压"的数据来源（库里别的用例可能留着状态不明的出金），别的都是真的 */
  MonitorService withBacklog(FundsHealth.PayoutBacklog b) {
    FundsHealth stub = new FundsHealth() {
      @Override
      public PayoutBacklog payoutBacklog() {
        return b;
      }

      @Override
      public WalletCheck checkWallets() {
        throw new UnsupportedOperationException();
      }

      @Override
      public WalletCheck checkCustomer(long customerId) {
        throw new UnsupportedOperationException();
      }
    };
    return new MonitorService(rules, counts, gateway, rebate, stub, mail, effective, clock);
  }

  @Test
  @DisplayName("出金付款积压：最老一张 30 分钟不提醒、30 分 1 秒高级提醒发财务（出金付款异常类）；清掉自动关")
  void payout() {
    LocalDateTime now = LocalDateTime.ofInstant(T0, ZoneOffset.UTC);
    withBacklog(new FundsHealth.PayoutBacklog(2, Optional.of(now.minusMinutes(30)), Optional.of("WDR-310304-000001"))).checkPayout();
    assertThat(alertsOf(MonitorService.T_PAYOUT)).isEmpty();
    withBacklog(new FundsHealth.PayoutBacklog(2, Optional.of(now.minusMinutes(30).minusSeconds(1)), Optional.of("WDR-310304-000001"))).checkPayout();
    assertThat(alertsOf(MonitorService.T_PAYOUT)).hasSize(1);
    assertThat((String) alertsOf(MonitorService.T_PAYOUT).get(0).get("body_zh")).contains("有 2 笔").contains("WDR-310304-000001").contains("已等 30 分钟");
    assertThat(recipients()).containsExactly(FIN);
    withBacklog(new FundsHealth.PayoutBacklog(0, Optional.empty(), Optional.empty())).checkPayout();
    assertThat(alertsOf(MonitorService.T_PAYOUT).get(0)).containsEntry("status", "ACK");
  }

  @Test
  @DisplayName("出金付款积压的口径（真库）：状态不明从第一次进不明起算、付款中 + 拒绝未确认从最后更新起算，取最老的；待付款、已完成不算")
  void payoutBacklogQuery() {
    String a = "B67A" + System.nanoTime() % 1_000_000_000L;
    String b = "B67B" + System.nanoTime() % 1_000_000_000L;
    String c = "B67C" + System.nanoTime() % 1_000_000_000L;
    LocalDateTime t = LocalDateTime.of(2001, 1, 1, 0, 0);
    try {
      jdbc.update("INSERT INTO fund_tx (tx_no, type, status, amount, unknown_at_utc, created_at, updated_at) VALUES (?, 'WITHDRAW', 'PAYOUT_UNKNOWN', 10, ?, ?, ?)", a,
          t.plusDays(1), t, t.plusDays(5));
      jdbc.update("INSERT INTO fund_tx (tx_no, type, status, payout_state, amount, created_at, updated_at) VALUES (?, 'WITHDRAW', 'PAYING', 'REJECTED_UNCONFIRMED', 10, ?, ?)",
          b, t, t.plusDays(2));
      jdbc.update("INSERT INTO fund_tx (tx_no, type, status, amount, created_at, updated_at) VALUES (?, 'WITHDRAW', 'WAIT_PAYMENT', 10, ?, ?)", c, t, t);
      FundsHealth.PayoutBacklog bl = funds.payoutBacklog();
      assertThat(bl.count()).isGreaterThanOrEqualTo(2);
      assertThat(bl.oldestTxNo()).contains(a);
      assertThat(bl.oldestSinceUtc()).contains(t.plusDays(1));
      jdbc.update("UPDATE fund_tx SET status = 'DONE' WHERE tx_no = ?", a);
      assertThat(funds.payoutBacklog().oldestTxNo()).as("付款中 + 拒绝未确认按最后更新算").contains(b);
    } finally {
      jdbc.update("DELETE FROM fund_tx WHERE tx_no IN (?, ?, ?)", a, b, c);
    }
  }

  // ------------------------------------------------------------------ TopUP 回调验签失败

  void badCallback(int i) {
    try {
      topup.handle("{\"type\":\"deposit\"}", Map.of("X-TopUP-Event-Id", "b67-sig-" + i, "X-TopUP-Timestamp", "1", "X-TopUP-Signature", "bad"));
    } catch (BizException e) {
      assertThat(e.code()).isEqualTo("TOPUP_SIGNATURE");
    }
  }

  @Test
  @DisplayName("TopUP 回调验签失败：真回调验签失败一次计一次；这一小时 4 次不提醒、5 次高级提醒发安全类收件人 + 提醒邮箱验签失败类；下个小时归零自动关")
  void sigFails() {
    for (int i = 0; i < 4; i++) badCallback(i);
    assertThat(counts.count(MonitorCounts.TOPUP_SIG_FAIL, counts.hourNow())).isEqualTo(4);
    service.checkSigFails();
    assertThat(alertsOf(MonitorService.T_SIG)).isEmpty();
    badCallback(4);
    service.checkSigFails();
    assertThat(alertsOf(MonitorService.T_SIG)).hasSize(1);
    assertThat(alertsOf(MonitorService.T_SIG).get(0)).containsEntry("level", "HIGH").containsEntry("title_zh", "TopUP 回调验签失败这一小时 5 次");
    assertThat(recipients()).isEqualTo(union(SECURITY, SIG));
    clock.set(Instant.parse("2031-03-04T06:00:01Z"));
    service.checkSigFails();
    assertThat(alertsOf(MonitorService.T_SIG).get(0)).containsEntry("status", "ACK");
  }

  // ------------------------------------------------------------------ 磁盘

  @Test
  @DisplayName("磁盘：69% 不提醒、70% 中级提醒发 Amos（SECURITY_ALERT_EMAILS）；降回 69% 自动关；不在 0～100 拒绝")
  void disk() {
    assertThat(impl.disk("/opt/crm", 69)).isFalse();
    assertThat(alertsOf(MonitorService.T_DISK)).isEmpty();
    assertThat(impl.disk("/opt/crm", 70)).isTrue();
    assertThat(alertsOf(MonitorService.T_DISK)).hasSize(1);
    assertThat(alertsOf(MonitorService.T_DISK).get(0)).containsEntry("level", "MEDIUM").containsEntry("title_zh", "磁盘用量 70%：/opt/crm");
    assertThat(recipients()).isEqualTo(SECURITY);
    assertThat(subjects()).containsExactly("【普通提醒】磁盘用量 70%：/opt/crm / [Normal alert] Disk usage 70%: /opt/crm");
    impl.disk("/opt/crm", 69);
    assertThat(alertsOf(MonitorService.T_DISK).get(0)).containsEntry("status", "ACK");
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> impl.disk("/", 101)).isInstanceOf(IllegalArgumentException.class);
  }

  // ------------------------------------------------------------------ 邮件连续失败

  void outbox(String status) {
    jdbc.update("INSERT INTO mail_outbox (kind, to_addr, subject, body, status, attempts, next_at, created_at) VALUES ('B67_TEST', 'x@example.test', 's', NULL, ?, 3, ?, ?)",
        status, LocalDateTime.of(2031, 3, 4, 5, 0), LocalDateTime.of(2031, 3, 4, 5, 0));
  }

  static AdminContext sa() {
    return new AdminContext(1, "SA", "sa@example.test", "sa", Set.of(), "127.0.0.1", "h", false);
  }

  @Test
  @DisplayName("邮件连续失败：最近 4 封失败不提醒、5 封高级提醒发 Amos + 超管首页待办；非超管看不到；又发出去一封 → 自动关、待办消失")
  void mailFails() {
    outbox("SENT");
    for (int i = 0; i < 4; i++) outbox("FAILED");
    outbox("PENDING");
    assertThat(mail.trailingFailures(5)).isEqualTo(4);
    service.checkMail();
    assertThat(alertsOf(MonitorService.T_MAIL)).isEmpty();
    assertThat(mailTodo.items(sa())).isEmpty();
    outbox("FAILED");
    service.checkMail();
    assertThat(alertsOf(MonitorService.T_MAIL)).hasSize(1);
    assertThat(alertsOf(MonitorService.T_MAIL).get(0)).containsEntry("level", "HIGH").containsEntry("title_zh", "邮件连续 5 封发送失败");
    assertThat(recipients()).isEqualTo(SECURITY);
    assertThat(mailTodo.items(sa())).hasSize(1);
    assertThat(mailTodo.items(sa()).get(0).titleZh()).startsWith("邮件连续发送失败");
    assertThat(mailTodo.items(new AdminContext(2, "F", "f@example.test", "fin", Set.of("XT-01", "MT-03"), "127.0.0.1", "h", false))).as("只给超管").isEmpty();
    outbox("SENT");
    service.checkMail();
    assertThat(alertsOf(MonitorService.T_MAIL).get(0)).containsEntry("status", "ACK");
    assertThat(mailTodo.items(sa())).isEmpty();
  }

  // ------------------------------------------------------------------ 限流 429

  @Test
  @DisplayName("限流 429：验证码 / 登录被拦（TOO_FREQUENT、RATE_LIMITED）按全站、IP、网段各计一次，查询排队 BUSY 不计；全站 199 不提醒、200 中级；同一 IP 49 不提醒、50 中级；都发 Amos + 安全")
  void rateLimit() {
    MockHttpServletRequest req = new MockHttpServletRequest();
    req.setRemoteAddr("203.0.113.7");
    assertThat(handler.biz(new BizException(429, "TOO_FREQUENT", "太频繁"), req).getStatusCode().value()).isEqualTo(429);
    handler.biz(new BizException(429, "RATE_LIMITED", "太频繁"), req);
    handler.biz(new BizException(429, "BUSY", "排队"), req);
    handler.biz(new BizException(400, "TOO_FREQUENT", "不是 429"), req);
    LocalDateTime hour = counts.hourNow();
    // #113 审查 🟡4：请求线程上只在内存里加，写进库之前库里还是 0
    assertThat(counts.count(MonitorCounts.RL429, hour)).isZero();
    assertThat(counts.flush()).as("全站、IP、网段三行").isEqualTo(3);
    assertThat(counts.count(MonitorCounts.RL429, hour)).isEqualTo(2);
    assertThat(counts.count(MonitorCounts.RL429_IP + "203.0.113.7", hour)).isEqualTo(2);
    assertThat(counts.count(MonitorCounts.RL429_NET + "203.0.113.0/24", hour)).isEqualTo(2);

    jdbc.update("UPDATE monitor_count SET n = 199 WHERE kind = ? AND hour_utc = ?", MonitorCounts.RL429, hour);
    jdbc.update("UPDATE monitor_count SET n = 49 WHERE kind IN (?, ?) AND hour_utc = ?", MonitorCounts.RL429_IP + "203.0.113.7", MonitorCounts.RL429_NET + "203.0.113.0/24", hour);
    service.checkRateLimit();
    assertThat(alertsOf(MonitorService.T_RL)).isEmpty();
    handler.biz(new BizException(429, "TOO_FREQUENT", "太频繁"), req);
    service.checkRateLimit();
    List<Map<String, Object>> a = alertsOf(MonitorService.T_RL);
    assertThat(a).extracting(m -> (String) m.get("open_key")).containsExactlyInAnyOrder("MON:MON_RATE_LIMIT:ALL", "MON:MON_RATE_LIMIT:IP:203.0.113.7",
        "MON:MON_RATE_LIMIT:NET:203.0.113.0/24");
    assertThat(a).allMatch(m -> "MEDIUM".equals(m.get("level")));
    assertThat(recipients()).isEqualTo(SECURITY);
    assertThat(subjects()).contains("【普通提醒】限流：这一小时拦下验证码、登录请求 200 次 / [Normal alert] Rate limit: 200 code / sign-in requests blocked this hour");
  }

  @Test
  @DisplayName("#113 复审 🟡A：同一个 /48 里换 300 个 /64 各被拦一次 → 网段计 300、全站计 300，按 /64 的键这一小时最多 16 个（内存里的待写计数、monitor_count 行数都有上限）；已经记过的 /64 照加")
  void rateLimitKeysBoundedPerNet() {
    int g = 0x100 + (int) (System.nanoTime() % 0xe00);
    String net = "2001:db8:" + Integer.toHexString(g);
    LocalDateTime hour = counts.hourNow();
    for (int i = 0; i < 300; i++) {
      MockHttpServletRequest req = new MockHttpServletRequest();
      req.setRemoteAddr(net + ":" + Integer.toHexString(i) + "::1");
      handler.biz(new BizException(429, "TOO_FREQUENT", "太频繁"), req);
    }
    MockHttpServletRequest first = new MockHttpServletRequest();
    first.setRemoteAddr(net + ":0::2");
    handler.biz(new BizException(429, "TOO_FREQUENT", "太频繁"), first);
    assertThat(counts.flush()).as("全站 1 + 网段 1 + /64 最多 16").isEqualTo(18);
    assertThat(counts.count(MonitorCounts.RL429_NET + net + "::/48", hour)).isEqualTo(301);
    assertThat(counts.count(MonitorCounts.RL429, hour)).isEqualTo(301);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM monitor_count WHERE kind LIKE ? AND hour_utc = ?", Long.class, MonitorCounts.RL429_IP + net + ":%", hour))
        .isEqualTo(MonitorCounts.MAX_CHILDREN_PER_PARENT);
    assertThat(counts.count(MonitorCounts.RL429_IP + net + ":0::/64", hour)).as("记过的 /64 照加").isEqualTo(2);
  }

  /** 这一小时某个 IP 被拦 n 次（经请求线程那条路记，再写进库） */
  void blocked(String ip, int n) {
    MockHttpServletRequest req = new MockHttpServletRequest();
    req.setRemoteAddr(ip);
    for (int i = 0; i < n; i++) handler.biz(new BizException(429, "TOO_FREQUENT", "太频繁"), req);
    counts.flush();
  }

  List<String> openRl() {
    return jdbc.queryForList("SELECT open_key FROM mt_alert WHERE category = ? AND status = 'OPEN' ORDER BY open_key", String.class, MonitorService.T_RL);
  }

  @Test
  @DisplayName("#113 审查 🔴1 限流按 IP / 网段：这一小时 50 次 → 两条提醒；下个小时归零 → 两条都自动关；再涨到 50 → 再提醒、再发信")
  void rateLimitPerSourceAutoCloses() {
    blocked("198.51.100.9", 50);
    service.checkRateLimit();
    assertThat(openRl()).containsExactly("MON:MON_RATE_LIMIT:IP:198.51.100.9", "MON:MON_RATE_LIMIT:NET:198.51.100.0/24");
    long m1 = mails();
    assertThat(m1).as("两条各发 Amos + 安全两个地址").isEqualTo(4);

    clock.set(Instant.parse("2031-03-04T06:02:00Z"));
    service.checkRateLimit();
    assertThat(openRl()).as("下个小时这个 IP 一次都没被拦：按 IP、按网段的都自动关").isEmpty();
    assertThat(jdbc.queryForList("SELECT CONCAT(status, '/', IFNULL(ack_by, '-')) FROM mt_alert WHERE category = ? ORDER BY id", String.class, MonitorService.T_RL))
        .as("系统关（ack_by 空）").containsExactly("ACK/-", "ACK/-");

    blocked("198.51.100.9", 50);
    service.checkRateLimit();
    assertThat(openRl()).as("又涨上来 → 再提醒").containsExactly("MON:MON_RATE_LIMIT:IP:198.51.100.9", "MON:MON_RATE_LIMIT:NET:198.51.100.0/24");
    assertThat(mails()).as("新的一小时有名额 → 再发信").isEqualTo(m1 + 4);
  }

  @Test
  @DisplayName("#113 审查 🟡2：拿到名额之后发信那一步失败 → 提醒行、名额一起回滚（名额不白用）；下一轮照常写行、发信")
  void quotaRolledBackWhenMailFails() {
    String key = "MON:MON_DISK:/b67-quota";
    MtAlerts.Alert a = new MtAlerts.Alert(MtAlerts.Level.MEDIUM, MonitorService.T_DISK, key, "磁盘用量 90%", "Disk 90%", "测试", "test");
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> alerts.raiseMonitor(a, Set.of(), true, () -> {
      assertThat(counts.once(MonitorService.T_DISK + ":/b67-quota")).isTrue();
      throw new IllegalStateException("模拟：发件箱写不进去");
    })).hasMessageContaining("模拟");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM monitor_count WHERE kind LIKE 'GATE:%'", Long.class)).as("名额回滚了").isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE open_key = ?", Long.class, key)).as("提醒行也回滚了").isZero();
    assertThat(alerts.raiseMonitor(a, Set.of(), true, () -> counts.once(MonitorService.T_DISK + ":/b67-quota"))).isTrue();
    assertThat(mails()).as("名额还在 → 这次发出去（安全类两个地址）").isEqualTo(2);
  }

  // ------------------------------------------------------------------ 去重

  @Test
  @DisplayName("两个实例同时判同一件事（验签失败 5 次）：8 个线程各用一个监控实例同时判 5 轮，只有一条提醒、一组邮件")
  void twoInstancesOneAlert() throws Exception {
    for (int i = 0; i < 5; i++) counts.hit(MonitorCounts.TOPUP_SIG_FAIL);
    int n = 8;
    ExecutorService pool = Executors.newFixedThreadPool(n);
    try {
      for (int round = 0; round < 5; round++) {
        CyclicBarrier go = new CyclicBarrier(n);
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
          MonitorService other = new MonitorService(rules, counts, gateway, rebate, funds, mail, effective, clock);
          fs.add(pool.submit(() -> {
            go.await();
            other.checkSigFails();
            return null;
          }));
        }
        for (Future<?> f : fs) f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    assertThat(alertsOf(MonitorService.T_SIG)).hasSize(1);
    assertThat(mails()).as("安全类 2 个 + 验签失败类 1 个，各一封").isEqualTo(3);
  }

  @Test
  @DisplayName("crm-keyedalerts-deadlock#1：同一件事处理掉以后几个实例同时再判（唯一索引上留着打了删除标记的旧 K）——40 轮 × 8 个实例，每轮正好一条待处理、"
      + "谁都不报错（以前查重拿共享锁、再插同一个空位互相等，判死锁）；这一小时只发一组信")
  void reRaiseAfterAckNoDeadlock() throws Exception {
    for (int i = 0; i < 5; i++) counts.hit(MonitorCounts.TOPUP_SIG_FAIL);
    int n = 8;
    ExecutorService pool = Executors.newFixedThreadPool(n);
    // 另一个连接拿住一个旧快照：清理线程（purge）清不掉删除标记的旧 K（线上有长事务、purge 跟不上时就是这样），每轮都一定撞上
    try (java.sql.Connection hold = jdbc.getDataSource().getConnection()) {
      hold.setAutoCommit(false);
      try (java.sql.Statement st = hold.createStatement()) {
        st.execute("START TRANSACTION WITH CONSISTENT SNAPSHOT");
      }
      for (int round = 0; round < 40; round++) {
        // 处理掉（open_key_u 变空，唯一索引上留下删除标记的 K）
        jdbc.update("UPDATE mt_alert SET status = 'ACK', ack_by = 1 WHERE category = ? AND status = 'OPEN'", MonitorService.T_SIG);
        CyclicBarrier go = new CyclicBarrier(n);
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
          MonitorService other = new MonitorService(rules, counts, gateway, rebate, funds, mail, effective, clock);
          fs.add(pool.submit(() -> {
            go.await();
            other.checkSigFails();
            return null;
          }));
        }
        for (Future<?> f : fs) f.get();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE category = ? AND status = 'OPEN'", Long.class, MonitorService.T_SIG))
            .as("第 %d 轮：正好一条待处理", round).isEqualTo(1);
      }
      hold.rollback();
    } finally {
      pool.shutdownNow();
    }
    assertThat(alertsOf(MonitorService.T_SIG)).hasSize(40);
    assertThat(mails()).as("同一小时只发第一组（安全类 2 个 + 验签失败类 1 个）").isEqualTo(3);
  }

  @Test
  @org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
  @DisplayName("crm-keyedalerts-deadlock#1 定点复现：另一个连接先对删除标记的旧 K 拿共享锁、再插 K，和写提醒互相等插入意向锁 → MySQL 回滚写提醒那一方；"
      + "写提醒死锁后重来，看到对方已提交的 K，按\"已有一条待处理\"返回，不报错；只留一条待处理")
  void deadlockLoserRetries(org.springframework.boot.test.system.CapturedOutput out) throws Exception {
    String key = "MON:MON_DLTEST:X";
    java.time.LocalDateTime at = java.time.LocalDateTime.ofInstant(T0, ZoneOffset.UTC);
    jdbc.update("INSERT INTO mt_alert (level, category, title_zh, title_en, body_zh, body_en, status, created_at, open_key) VALUES ('HIGH', 'MON_DLTEST', 't', 't', 'b', 'b',"
        + " 'OPEN', ?, ?)", at, key);
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try (java.sql.Connection hold = app.crm.testsupport.LockWaits.connect(env); java.sql.Connection a = app.crm.testsupport.LockWaits.connect(env)) {
      // 先拿住旧快照、再处理掉：清理线程清不掉这条删除标记的 K
      hold.setAutoCommit(false);
      try (java.sql.Statement st = hold.createStatement()) {
        st.execute("START TRANSACTION WITH CONSISTENT SNAPSHOT");
      }
      jdbc.update("UPDATE mt_alert SET status = 'ACK', ack_by = 1 WHERE open_key = ?", key);
      a.setAutoCommit(false);
      try (java.sql.PreparedStatement ps = a.prepareStatement("INSERT INTO mt_alert (level, category, title_zh, title_en, body_zh, body_en, status, created_at)"
          + " VALUES ('MEDIUM', 'MON_DLTEST', 'j', 'j', 'j', 'j', 'ACK', ?)")) {
        // 对方先写 10 行别的：事务比写提醒那一方"重"，判死锁时 MySQL 回滚写提醒的那一方（回滚代价小的）
        for (int i = 0; i < 10; i++) {
          ps.setObject(1, at);
          ps.executeUpdate();
        }
      }
      try (java.sql.PreparedStatement ps = a.prepareStatement("SELECT id FROM mt_alert WHERE open_key_u = ? FOR SHARE")) {
        ps.setString(1, key);
        ps.executeQuery().close();
      }
      long aThread = app.crm.testsupport.LockWaits.threadId(a);
      Future<Boolean> f = pool.submit(() -> alerts.raiseMonitor(new MtAlerts.Alert(MtAlerts.Level.HIGH, "MON_DLTEST", key, "死锁复现", "deadlock repro", "b", "b"),
          Set.of(), false, null));
      app.crm.testsupport.LockWaits.await(env, aThread, () -> app.crm.testsupport.LockWaits.waitingFor(env, aThread), 1, List.of(f), "写提醒（等对方的共享间隙锁）");
      assertThat(f.isDone()).as("写提醒真的在等对方的共享锁").isFalse();
      try (java.sql.PreparedStatement ps = a.prepareStatement("INSERT INTO mt_alert (level, category, title_zh, title_en, body_zh, body_en, status, created_at, open_key)"
          + " VALUES ('HIGH', 'MON_DLTEST', 'a', 'a', 'a', 'a', 'OPEN', ?, ?)")) {
        ps.setObject(1, at);
        ps.setString(2, key);
        ps.executeUpdate();
      }
      a.commit();
      assertThat(f.get(30, java.util.concurrent.TimeUnit.SECONDS)).as("重来时看到对方已提交的 K：已有一条待处理").isFalse();
      hold.rollback();
    } finally {
      pool.shutdownNow();
    }
    assertThat(out.getAll()).as("真的撞上死锁、重来过").contains("写提醒遇到死锁（同一 open_key 几个实例同时插），第 1 次重来");
    assertThat(jdbc.queryForList("SELECT title_zh FROM mt_alert WHERE open_key_u = ?", String.class, key)).containsExactly("a");
  }

  @Test
  @DisplayName("crm-keyedalerts-deadlock#1：在调用方事务里写提醒撞上同样的死锁——不在这里重来（MySQL 已回滚调用方整个事务，重来会让调用方后面的写在一个新事务里提交），照常抛给调用方；调用方后面那行没写")
  void deadlockInCallerTxIsNotRetried() throws Exception {
    String key = "MON:MON_DLTEST:X";
    java.time.LocalDateTime at = java.time.LocalDateTime.ofInstant(T0, ZoneOffset.UTC);
    jdbc.update("INSERT INTO mt_alert (level, category, title_zh, title_en, body_zh, body_en, status, created_at, open_key) VALUES ('HIGH', 'MON_DLTEST', 't', 't', 'b', 'b',"
        + " 'OPEN', ?, ?)", at, key);
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try (java.sql.Connection hold = app.crm.testsupport.LockWaits.connect(env); java.sql.Connection a = app.crm.testsupport.LockWaits.connect(env)) {
      // 先拿住旧快照、再处理掉：清理线程清不掉这条删除标记的 K
      hold.setAutoCommit(false);
      try (java.sql.Statement st = hold.createStatement()) {
        st.execute("START TRANSACTION WITH CONSISTENT SNAPSHOT");
      }
      jdbc.update("UPDATE mt_alert SET status = 'ACK', ack_by = 1 WHERE open_key = ?", key);
      a.setAutoCommit(false);
      try (java.sql.PreparedStatement ps = a.prepareStatement("INSERT INTO mt_alert (level, category, title_zh, title_en, body_zh, body_en, status, created_at)"
          + " VALUES ('MEDIUM', 'MON_DLTEST', 'j', 'j', 'j', 'j', 'ACK', ?)")) {
        // 对方先写 10 行别的：事务比写提醒那一方"重"，判死锁时 MySQL 回滚写提醒的那一方（回滚代价小的）
        for (int i = 0; i < 10; i++) {
          ps.setObject(1, at);
          ps.executeUpdate();
        }
      }
      try (java.sql.PreparedStatement ps = a.prepareStatement("SELECT id FROM mt_alert WHERE open_key_u = ? FOR SHARE")) {
        ps.setString(1, key);
        ps.executeQuery().close();
      }
      long aThread = app.crm.testsupport.LockWaits.threadId(a);
      org.springframework.transaction.support.TransactionTemplate callerTx = new org.springframework.transaction.support.TransactionTemplate(txm);
      // 调用方事务里第一句就是写提醒（前面先写别的会改变等锁的位置，本机试过就撞不成死锁）；调用方在它后面还写一行
      Future<Boolean> f = pool.submit(() -> callerTx.execute(s -> {
        boolean r = alerts.raiseMonitor(new MtAlerts.Alert(MtAlerts.Level.HIGH, "MON_DLTEST", key, "死锁复现", "deadlock repro", "b", "b"), Set.of(), false, null);
        jdbc.update("INSERT INTO mt_alert (level, category, title_zh, title_en, body_zh, body_en, status, created_at) VALUES ('MEDIUM', 'MON_DLTEST', 'caller', 'c', 'c', 'c',"
            + " 'ACK', ?)", at);
        return r;
      }));
      app.crm.testsupport.LockWaits.await(env, aThread, () -> app.crm.testsupport.LockWaits.waitingFor(env, aThread), 1, List.of(f), "写提醒（等对方的共享间隙锁）");
      assertThat(f.isDone()).as("写提醒真的在等对方的共享锁").isFalse();
      try (java.sql.PreparedStatement ps = a.prepareStatement("INSERT INTO mt_alert (level, category, title_zh, title_en, body_zh, body_en, status, created_at, open_key)"
          + " VALUES ('HIGH', 'MON_DLTEST', 'a', 'a', 'a', 'a', 'OPEN', ?, ?)")) {
        ps.setObject(1, at);
        ps.setString(2, key);
        ps.executeUpdate();
      }
      a.commit();
      assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> f.get(30, java.util.concurrent.TimeUnit.SECONDS)))
          .as("死锁照常抛给调用方").hasRootCauseInstanceOf(java.sql.SQLException.class)
          .rootCause().extracting(t -> ((java.sql.SQLException) t).getErrorCode()).isEqualTo(1213);
      hold.rollback();
    } finally {
      pool.shutdownNow();
    }
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE title_zh = 'caller'", Long.class)).as("调用方整个事务回滚了").isZero();
    assertThat(jdbc.queryForList("SELECT title_zh FROM mt_alert WHERE open_key_u = ?", String.class, key)).containsExactly("a");
  }

  @Test
  @DisplayName("处理掉、条件还在：同一小时再记一条、不发信；下个小时补发（#113 审查 🟡1：名额只闸邮件）")
  void ackedStillOn() {
    for (int i = 0; i < 5; i++) counts.hit(MonitorCounts.TOPUP_SIG_FAIL);
    service.checkSigFails();
    jdbc.update("UPDATE mt_alert SET status = 'ACK', ack_by = 1 WHERE category = ?", MonitorService.T_SIG);
    clock.set(T0.plusSeconds(600));
    for (int i = 0; i < 5; i++) counts.hit(MonitorCounts.TOPUP_SIG_FAIL);
    service.checkSigFails();
    long m1 = mails();
    assertThat(alertsOf(MonitorService.T_SIG)).as("#113 🟡1：行照写（后台看得到）").hasSize(2);
    assertThat(m1).as("同一小时不再发信（安全类 2 个 + 验签失败类 1 个，只有第一次那 3 封）").isEqualTo(3);
    clock.set(Instant.parse("2031-03-04T06:01:00Z"));
    for (int i = 0; i < 5; i++) counts.hit(MonitorCounts.TOPUP_SIG_FAIL);
    service.checkSigFails();
    assertThat(alertsOf(MonitorService.T_SIG)).as("还是那条待处理的").hasSize(2);
    assertThat(mails()).as("下个小时补发一组").isEqualTo(6);
  }

  // ------------------------------------------------------------------ 外部心跳

  @Test
  @DisplayName("外部心跳（链第 ④ 步后）：本机假服务收到一次、不提醒；网址空 → 没配、不发；连不上 → 失败，一条高级提醒发运营 + Amos，正文不带网址；同一服务器日再失败不重复")
  void heartbeat() throws Exception {
    java.time.LocalDate day = java.time.LocalDate.of(2031, 3, 3);
    java.util.concurrent.atomic.AtomicInteger hits = new java.util.concurrent.atomic.AtomicInteger();
    com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/ping/b67", ex -> {
      hits.incrementAndGet();
      ex.sendResponseHeaders(200, 2);
      ex.getResponseBody().write("OK".getBytes());
      ex.close();
    });
    server.start();
    try {
      String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/ping/b67";
      assertThat(impl.heartbeat(day, new HeartbeatClient(url))).isEqualTo(app.crm.monitor.api.Monitor.Heartbeat.SENT);
      assertThat(hits.get()).isEqualTo(1);
      assertThat(impl.heartbeat(day, new HeartbeatClient(""))).isEqualTo(app.crm.monitor.api.Monitor.Heartbeat.NOT_CONFIGURED);
      assertThat(impl.heartbeat(day)).as("测试配置下网址是空的").isEqualTo(app.crm.monitor.api.Monitor.Heartbeat.NOT_CONFIGURED);
      assertThat(hits.get()).isEqualTo(1);
      assertThat(alertsOf(MonitorImpl.T_HEARTBEAT)).isEmpty();
    } finally {
      server.stop(0);
    }
    int port;
    try (java.net.ServerSocket s = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
      port = s.getLocalPort();
    }
    String dead = "http://127.0.0.1:" + port + "/ping/b67-secret-uuid";
    assertThat(impl.heartbeat(day, new HeartbeatClient(dead))).isEqualTo(app.crm.monitor.api.Monitor.Heartbeat.FAILED);
    assertThat(alertsOf(MonitorImpl.T_HEARTBEAT)).hasSize(1);
    assertThat(alertsOf(MonitorImpl.T_HEARTBEAT).get(0)).containsEntry("level", "HIGH").containsEntry("title_zh", "外部心跳没报到：2031-03-03");
    assertThat((String) alertsOf(MonitorImpl.T_HEARTBEAT).get(0).get("body_zh")).doesNotContain("b67-secret-uuid").contains("CRM_HEARTBEAT_URL");
    assertThat(recipients()).isEqualTo(union(SECURITY, OPS));
    assertThat(jdbc.queryForList("SELECT body FROM mail_outbox WHERE kind = 'MONITOR_ALERT'", String.class)).noneMatch(b -> b.contains("b67-secret-uuid"));
    jdbc.update("UPDATE mt_alert SET status = 'ACK', ack_by = 1 WHERE category = ?", MonitorImpl.T_HEARTBEAT);
    assertThat(impl.heartbeat(day, new HeartbeatClient(dead))).isEqualTo(app.crm.monitor.api.Monitor.Heartbeat.FAILED);
    assertThat(alertsOf(MonitorImpl.T_HEARTBEAT)).as("同一服务器日只提醒一次").hasSize(1);
  }

  // ------------------------------------------------------------------ 夜间任务链第 ⑤ 步

  MonitorImpl withChecks(FundsHealth.WalletCheck w, RebateHealth.Recheck r) {
    FundsHealth f = new FundsHealth() {
      @Override
      public PayoutBacklog payoutBacklog() {
        throw new UnsupportedOperationException();
      }

      @Override
      public WalletCheck checkWallets() {
        return w;
      }

      @Override
      public WalletCheck checkCustomer(long customerId) {
        throw new UnsupportedOperationException();
      }
    };
    RebateHealth rh = new RebateHealth() {
      @Override
      public Optional<Instant> dealsPulledTo() {
        return Optional.empty();
      }

      @Override
      public Recheck recheckDay(java.time.LocalDate serverDay) {
        return r;
      }
    };
    return new MonitorImpl(service, new HeartbeatClient(""), alerts, counts, f, rh, rules);
  }

  @Test
  @DisplayName("链第 ⑤ 步：钱包、重算都对得上 → 0 条；钱包 1 处、重算 1 条对不上 → 各一条高级提醒发安全类收件人，列出明细；同一服务器日重跑不重复")
  void nightlyChecks() {
    java.time.LocalDate day = java.time.LocalDate.of(2031, 3, 3);
    RebateHealth.Recheck okR = new RebateHealth.Recheck(day, 10, 0, List.of(), 1);
    var c = withChecks(new FundsHealth.WalletCheck(4, 0, List.of()), okR).nightlyChecks(day);
    assertThat(c).isEqualTo(new app.crm.monitor.api.Monitor.Checks(4, 0, 10, 0, 1));
    assertThat(alertsOf(MonitorImpl.T_WALLET)).isEmpty();
    assertThat(alertsOf(MonitorImpl.T_RECHECK)).isEmpty();

    var badW = new FundsHealth.WalletCheck(4, 1, List.of(new FundsHealth.WalletMismatch(77, 88, "MAIN", "BALANCE", new BigDecimal("101.00"), new BigDecimal("100.00"))));
    var badR = new RebateHealth.Recheck(day, 10, 1, List.of(new RebateHealth.Mismatch(5001, 9, new BigDecimal("2.06"), new BigDecimal("2.07"))), 0);
    withChecks(badW, badR).nightlyChecks(day);
    assertThat(alertsOf(MonitorImpl.T_WALLET)).hasSize(1);
    assertThat(alertsOf(MonitorImpl.T_WALLET).get(0)).containsEntry("level", "HIGH").containsEntry("title_zh", "钱包核对不一致：1 处（2031-03-03）");
    assertThat((String) alertsOf(MonitorImpl.T_WALLET).get(0).get("body_zh")).contains("钱包 77（客户 88，MAIN）余额：钱包里 101.00，按流水算 100.00").contains("没有自动改");
    assertThat(alertsOf(MonitorImpl.T_RECHECK)).hasSize(1);
    assertThat((String) alertsOf(MonitorImpl.T_RECHECK).get(0).get("body_zh")).contains("成交 5001 IB 9：明细 2.06，重算 2.07");
    assertThat(recipients()).isEqualTo(SECURITY);
    jdbc.update("UPDATE mt_alert SET status = 'ACK', ack_by = 1 WHERE category IN (?, ?)", MonitorImpl.T_WALLET, MonitorImpl.T_RECHECK);
    clock.set(T0.plus(Duration.ofHours(3)));
    withChecks(badW, badR).nightlyChecks(day);
    assertThat(alertsOf(MonitorImpl.T_WALLET)).as("同一服务器日重跑不重复发（4.9）").hasSize(1);
    assertThat(alertsOf(MonitorImpl.T_RECHECK)).hasSize(1);
  }

  // ------------------------------------------------------------------ crm-proto-gap-2 新 15：没确认的提醒每天再提醒

  /** 发给 to、主题含 text 的运行监控提醒（按 id） */
  List<String> subjectsTo(String to, String text) {
    return jdbc.queryForList("SELECT subject FROM mail_outbox WHERE kind = 'MONITOR_ALERT' AND to_addr = ? AND subject LIKE ? ORDER BY id", String.class, to, "%" + text + "%");
  }

  /** 主题含 text 的运行监控提醒发给了谁（去重） */
  Set<String> recipientsOf(String text) {
    return new TreeSet<>(jdbc.queryForList("SELECT to_addr FROM mail_outbox WHERE kind = 'MONITOR_ALERT' AND subject LIKE ?", String.class, "%" + text + "%"));
  }

  static MtAlerts.Alert rmd(String category, String key, String title) {
    return new MtAlerts.Alert(MtAlerts.Level.HIGH, category, category + ":" + key, title, title + " EN", "详情：" + title, "Detail: " + title);
  }

  Map<String, Object> rmdRow(String category, String key) {
    return jdbc.queryForMap("SELECT status, mail_route, remind_count FROM mt_alert WHERE open_key = ? ORDER BY id DESC LIMIT 1", category + ":" + key);
  }

  @Test
  @DisplayName("新 15 一条提醒没确认：发出满 24 小时（差 1 分钟不算）再发一封\"已经 1 天没确认\"给原来的收件人；同一天不再发；再满 24 小时\"已经 2 天\"；确认后不再提醒；同类新事件照常提醒、满 24 小时再提醒")
  void remindDaily() {
    String cat = "MON_RMD_A";
    assertThat(alerts.raiseMonitor(rmd(cat, "1", "提醒甲"), Set.of(app.crm.alert.api.AlertCategory.MT5), false, null)).isTrue();
    assertThat(rmdRow(cat, "1")).containsEntry("mail_route", "MT5");
    assertThat(subjectsTo(OPS, "提醒甲")).as("原来那封").hasSize(1);

    clock.set(T0.plus(Duration.ofHours(24).minusMinutes(1)));
    alerts.remindUnacked();
    assertThat(subjectsTo(OPS, "已经")).as("还差 1 分钟满 24 小时：不发").isEmpty();

    clock.set(T0.plus(Duration.ofHours(24)));
    assertThat(alerts.remindUnacked()).isGreaterThanOrEqualTo(1);
    assertThat(subjectsTo(OPS, "已经")).containsExactly("【高级提醒】已经 1 天没确认：提醒甲 / [High alert] Unacknowledged for 1 day(s): 提醒甲 EN");
    assertThat(recipientsOf("已经 1 天没确认：提醒甲")).as("收件人照原来那封：只有运营").containsExactly(OPS);
    assertThat(jdbc.queryForObject("SELECT body FROM mail_outbox WHERE kind = 'MONITOR_ALERT' AND subject LIKE '%已经 1 天没确认：提醒甲%'", String.class))
        .contains("详情：提醒甲").contains("已经 1 天没确认").contains("确认之前每天再提醒一次");
    alerts.remindUnacked();
    clock.set(T0.plus(Duration.ofHours(47)));
    alerts.remindUnacked();
    assertThat(subjectsTo(OPS, "已经")).as("同一天、离上次再提醒不满 24 小时：不再发").hasSize(1);

    clock.set(T0.plus(Duration.ofHours(48)));
    alerts.remindUnacked();
    assertThat(subjectsTo(OPS, "已经")).hasSize(2);
    assertThat(subjectsTo(OPS, "已经").get(1)).startsWith("【高级提醒】已经 2 天没确认：提醒甲");
    assertThat(rmdRow(cat, "1")).containsEntry("status", "OPEN").containsEntry("remind_count", 2L);

    assertThat(alerts.resolve(cat + ":1")).as("恢复自动关 / 确认").isTrue();
    clock.set(T0.plus(Duration.ofHours(96)));
    alerts.remindUnacked();
    assertThat(subjectsTo(OPS, "已经")).as("确认后不再提醒").hasSize(2);

    // 同类新事件照常提醒（同一个 openKey 关掉以后再出现是新的一条），它自己满 24 小时再提醒
    assertThat(alerts.raiseMonitor(rmd(cat, "1", "提醒甲"), Set.of(app.crm.alert.api.AlertCategory.MT5), false, null)).isTrue();
    assertThat(subjectsTo(OPS, "提醒甲")).as("新事件立即发").hasSize(4);
    clock.set(T0.plus(Duration.ofHours(96 + 23)));
    alerts.remindUnacked();
    assertThat(subjectsTo(OPS, "已经")).hasSize(2);
    clock.set(T0.plus(Duration.ofHours(96 + 24)));
    alerts.remindUnacked();
    assertThat(subjectsTo(OPS, "已经")).hasSize(3);
    assertThat(subjectsTo(OPS, "已经").get(2)).startsWith("【高级提醒】已经 1 天没确认：提醒甲");
  }

  @Test
  @DisplayName("新 15 同一类到期的合成一封（不按条轰炸），不同类各一封、各发原来的收件人（含安全提醒邮箱）；当初没发信的（名额没拿到、没有收件人记录）不再提醒")
  void remindMergedPerCategory() {
    Set<app.crm.alert.api.AlertCategory> mt5 = Set.of(app.crm.alert.api.AlertCategory.MT5);
    alerts.raiseMonitor(rmd("MON_RMD_B", "1", "提醒乙"), mt5, false, null);
    alerts.raiseMonitor(rmd("MON_RMD_B", "2", "提醒丙"), mt5, false, null);
    alerts.raiseMonitor(rmd("MON_RMD_C", "1", "提醒丁"), Set.of(app.crm.alert.api.AlertCategory.PAYOUT), true, null);
    assertThat(rmdRow("MON_RMD_C", "1")).containsEntry("mail_route", "PAYOUT,SEC");
    // 名额没拿到：行照写、没发信（mailed_at 空）
    alerts.raiseMonitor(rmd("MON_RMD_D", "1", "提醒戊"), mt5, false, () -> false);
    // 当初就不发信的（MT5 账号变更那种）：没有 mail_route
    jdbc.update("INSERT INTO mt_alert (level, category, title_zh, title_en, body_zh, body_en, status, created_at, mailed_at) VALUES ('HIGH', 'MON_RMD_E', '提醒己', 'x', 'x', 'x', 'OPEN', ?, ?)",
        LocalDateTime.ofInstant(T0, ZoneOffset.UTC), LocalDateTime.ofInstant(T0, ZoneOffset.UTC));

    clock.set(T0.plus(Duration.ofHours(25)));
    alerts.remindUnacked();
    assertThat(subjectsTo(OPS, "已经")).as("MON_RMD_B 两条合成一封").filteredOn(x -> x.contains("2 条提醒还没确认"))
        .containsExactly("【高级提醒】2 条提醒还没确认（最久的已经 1 天） / [High alert] 2 alerts still unacknowledged (oldest: 1 day(s))");
    String body = jdbc.queryForObject("SELECT body FROM mail_outbox WHERE kind = 'MONITOR_ALERT' AND to_addr = ? AND subject LIKE '%2 条提醒还没确认%'", String.class, OPS);
    assertThat(body).contains("· 提醒乙（已经 1 天没确认）").contains("· 提醒丙（已经 1 天没确认）");
    assertThat(recipientsOf("已经 1 天没确认：提醒丁")).as("出金类 + 安全提醒邮箱，不发运营").isEqualTo(union(SECURITY, FIN));
    assertThat(recipientsOf("提醒戊")).as("当初没发信的不再提醒").isEmpty();
    assertThat(recipientsOf("提醒己")).isEmpty();
    assertThat(rmdRow("MON_RMD_D", "1")).containsEntry("remind_count", 0L);
    assertThat(jdbc.queryForObject("SELECT remind_count FROM mt_alert WHERE category = 'MON_RMD_E'", Long.class)).isZero();

    long before = jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'MONITOR_ALERT'", Long.class);
    alerts.remindUnacked();
    assertThat(recipientsOf("提醒乙")).hasSize(1);
    assertThat(subjectsTo(OPS, "还没确认")).as("同一轮再跑不重发").hasSize(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'MONITOR_ALERT'", Long.class)).isEqualTo(before);
  }

  @Test
  @DisplayName("#271 审查 🟡2：再提醒时一个收件人也没有——不发信、不算发了、\"再提醒时刻\"不更新；名单补上后下一轮（不用再等 24 小时）就发")
  void remindNoRecipientsRetriesNextRound() {
    alerts.raiseMonitor(rmd("MON_RMD_G", "1", "提醒辛"), Set.of(app.crm.alert.api.AlertCategory.MT5), false, null);
    assertThat(subjectsTo(OPS, "提醒辛")).as("原来那封").hasSize(1);
    jdbc.update("DELETE FROM alert_recipient WHERE email = ?", OPS);
    long before = mails();

    clock.set(T0.plus(Duration.ofHours(24)));
    assertThat(alerts.remindUnacked()).as("没发出去不算").isZero();
    assertThat(mails()).isEqualTo(before);
    assertThat(rmdRow("MON_RMD_G", "1")).containsEntry("status", "OPEN").containsEntry("remind_count", 0L);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE category = 'MON_RMD_G' AND reminded_at IS NOT NULL", Long.class)).as("再提醒时刻没动").isZero();

    jdbc.update("INSERT INTO alert_recipient (category, email, created_at) VALUES ('MT5', ?, ?)", OPS, LocalDateTime.of(2031, 1, 1, 0, 0));
    clock.set(T0.plus(Duration.ofHours(25)));
    assertThat(alerts.remindUnacked()).isEqualTo(1);
    assertThat(subjectsTo(OPS, "已经")).containsExactly("【高级提醒】已经 1 天没确认：提醒辛 / [High alert] Unacknowledged for 1 day(s): 提醒辛 EN");
    assertThat(rmdRow("MON_RMD_G", "1")).containsEntry("remind_count", 1L);
  }

  @Test
  @DisplayName("#271 审查 🟡1：一天（UTC）再提醒最多 20 封（默认），第 21 类当天不发；第二天接着发")
  void remindDailyCap() {
    Set<app.crm.alert.api.AlertCategory> mt5 = Set.of(app.crm.alert.api.AlertCategory.MT5);
    for (int i = 0; i <= 20; i++) {
      alerts.raiseMonitor(rmd(String.format("MON_RMD_CAP%02d", i), "1", String.format("上限%02d", i)), mt5, false, null);
    }
    clock.set(T0.plus(Duration.ofHours(24)));
    assertThat(alerts.remindUnacked()).isEqualTo(20);
    assertThat(subjectsTo(OPS, "已经")).hasSize(20).noneMatch(x -> x.contains("上限20"));
    assertThat(rmdRow("MON_RMD_CAP20", "1")).containsEntry("remind_count", 0L);

    clock.set(T0.plus(Duration.ofHours(25)));
    assertThat(alerts.remindUnacked()).as("同一天到上限了：不再发").isZero();
    assertThat(subjectsTo(OPS, "已经")).hasSize(20);

    clock.set(LocalDateTime.ofInstant(T0, ZoneOffset.UTC).toLocalDate().plusDays(2).atStartOfDay().toInstant(ZoneOffset.UTC));
    assertThat(alerts.remindUnacked()).as("第二天（UTC）接着发剩下的").isEqualTo(1);
    assertThat(subjectsTo(OPS, "已经 1 天没确认：上限20")).hasSize(1);
    assertThat(rmdRow("MON_RMD_CAP20", "1")).containsEntry("remind_count", 1L);
  }

  @Test
  @DisplayName("新 15 几个实例同时跑再提醒：同一条只发一封（先条件更新认领）")
  void remindConcurrent() throws Exception {
    alerts.raiseMonitor(rmd("MON_RMD_F", "1", "提醒庚"), Set.of(app.crm.alert.api.AlertCategory.MT5), false, null);
    clock.set(T0.plus(Duration.ofHours(24)));
    int n = 4;
    CyclicBarrier go = new CyclicBarrier(n);
    ExecutorService pool = Executors.newFixedThreadPool(n);
    try {
      List<Future<Integer>> fs = new ArrayList<>();
      for (int i = 0; i < n; i++) fs.add(pool.submit(() -> {
        go.await();
        return alerts.remindUnacked();
      }));
      for (Future<Integer> f : fs) f.get();
    } finally {
      pool.shutdownNow();
    }
    assertThat(subjectsTo(OPS, "已经 1 天没确认：提醒庚")).hasSize(1);
    assertThat(rmdRow("MON_RMD_F", "1")).containsEntry("remind_count", 1L);
  }

  @Test
  @DisplayName("新 15 MtAlerts.raise 的提醒（原来发提醒邮箱\"未配返佣的成交\"那一类）没确认：满 24 小时照样再提醒，发同一类的收件人")
  void remindRaise() {
    jdbc.update("INSERT INTO alert_recipient (category, email, created_at) VALUES ('NORULE', ?, ?)", NORULE_TO, LocalDateTime.of(2031, 1, 1, 0, 0));
    assertThat(alerts.raise(rmd("MON_RMD_G", "1", "提醒辛"))).isTrue();
    assertThat(rmdRow("MON_RMD_G", "1")).containsEntry("mail_route", "NORULE");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'REBATE_ALERT' AND to_addr = ? AND subject LIKE '%提醒辛%'", Long.class, NORULE_TO))
        .as("原来那封（REBATE_ALERT）").isEqualTo(1);
    clock.set(T0.plus(Duration.ofHours(24)));
    alerts.remindUnacked();
    assertThat(subjectsTo(NORULE_TO, "已经 1 天没确认：提醒辛")).hasSize(1);
    assertThat(recipientsOf("已经 1 天没确认：提醒辛")).containsExactly(NORULE_TO);
  }
}
