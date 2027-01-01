package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.customer.api.Customers;
import app.crm.funds.api.Wallets;
import app.crm.funds.api.WithdrawalPayoutOps;
import app.crm.kyc.KycSamples;
import app.crm.kyc.api.Kyc;
import app.crm.kyc.internal.KycService;
import app.crm.payment.deposit.DepositAddressService;
import app.crm.payment.deposit.TopUpCallbackService;
import app.crm.payment.fake.FakeTopUp;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;

/**
 * 敏感字段出口的<b>行为扫描</b>（#122 复审 🔴R2）：不看源码怎么写，只看接口实际吐出了什么。
 *
 * <p>做法：
 * <ol>
 *   <li>造一份带"哨兵值"的数据——一个交易账号（随机登录号 + 随机组名，KH-15 管）、一张出金单（完整 TRON 地址，KH-06 管）、
 *       一份已通过的 KYC（审核人是随机名字的客服、审核时刻拨到一个可识别的秒，KH-05 管）；这个客户同时是一级 IB、名下销售是 sl，sl 和 slm 在一个团队。</li>
 *   <li>从 Spring 实际注册的路由表里取出全部 {@code GET /api/admin/**}；路径变量按 {@link #fill} 用造好的数据填，必填的查询参数按 {@link #QUERY} 补；
 *       填不了的必须登记在 {@code sensitive-exit-scan.json} 的 unscanned 里写理由（没扫名单和 allow 都只许变短：{@code scripts/check-scan-registry.mjs} 在 CI 里和 staging 比）。</li>
 *   <li>超管先把每个接口调一遍：必须 200（证明参数填对了、真的扫到了），而且合起来看得到全部哨兵值（证明数据造对了）。</li>
 *   <li>再用每个缺 KH-15 / KH-06 / KH-05 的<b>真实预置角色</b>（从 /me 取权限点，不写死）把每个接口调一遍，整份响应正文里出现该权限点的哨兵原文就红，
 *       除非 allow 里登记了"角色 权限点 接口"和该角色本就有权看的理由。出金地址看完整原文（前 6 后 4 的打码不算）。</li>
 * </ol>
 * 原来的 {@code SensitiveFieldExitsTest} 留作登记表，它不核守卫；守卫靠这条。
 *
 * <p><b>看不到的</b>：非 GET 接口的返回（POST 的返回体靠审查；预填类 GET 已扫）；门户接口；非 JSON 的二进制正文（证件图片）里的原文；
 * KYC 审核状态这种取值通用的字段（"APPROVED"到处都有，没法做哨兵，审核人和审核时刻能识别）；列表翻页以后的页（本用例的数据是最新造的，落在第一页）；
 * 超管 200 但本角色 403 的接口自然不会漏，不单独报。
 */
@org.springframework.test.context.TestPropertySource(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-sensitive-exit-scan")
class SensitiveExitScanTest extends ApprovalTestSupport {
  static final String TRON_ADDRESS = "TPL3gGZGY7JtWyEh512vRhYyYFTLPgWcxu";
  static final Path REGISTRY = Path.of("src/test/resources/sensitive-exit-scan.json");
  static final List<String> PERMS = List.of("KH-15", "KH-06", "KH-05");
  static volatile Clock now = Clock.systemUTC();
  static final FakeTopUp TOPUP = new FakeTopUp("ses-key", "ses-secret", new Clock() {
    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now.instant();
    }
  });

  static {
    TOPUP.start();
  }

  @DynamicPropertySource
  static void topup(DynamicPropertyRegistry r) {
    r.add("crm.payment.topup.url", TOPUP::baseUrl);
    r.add("crm.payment.topup.key", () -> "ses-key");
    r.add("crm.payment.topup.secret", () -> "ses-secret");
  }

  /**
   * #342 审查 crm-review#69 🔴1：MT5 网关只换"按单号查余额成交"这一个方法，登记过的备注给回造好的两笔（同单号多笔），
   * 其余备注和其余命令一律照原样走父类（地址、令牌取和正式 Bean 同一组配置），别的接口的行为不变
   */
  static final class SameNoGateway extends app.crm.mtsync.api.MtGatewayClient {
    final Map<String, List<Map<String, Object>>> byRemark = new java.util.concurrent.ConcurrentHashMap<>();

    SameNoGateway(String url, String token, Duration connect, Duration fundRead) {
      super(url, token, connect, fundRead);
    }

    @Override
    public List<Map<String, Object>> findBalanceDeals(long login, String remark, Instant fromUtc, Instant toUtc) {
      List<Map<String, Object>> l = byRemark.get(remark);
      return l != null ? l : super.findBalanceDeals(login, remark, fromUtc, toUtc);
    }
  }

  @org.springframework.boot.test.context.TestConfiguration
  static class GatewayCfg {
    @org.springframework.context.annotation.Bean
    @org.springframework.context.annotation.Primary
    SameNoGateway sameNoGateway(@org.springframework.beans.factory.annotation.Value("${CRM_GATEWAY_URL:}") String url,
        @org.springframework.beans.factory.annotation.Value("${mt.gateway.token:${GATEWAY_SERVICE_TOKEN:}}") String token,
        @org.springframework.beans.factory.annotation.Value("${mt.gateway.connect-timeout:1s}") Duration connect,
        @org.springframework.beans.factory.annotation.Value("${mt.gateway.fund-read-timeout:15s}") Duration fundRead) {
      return new SameNoGateway(url, token, connect, fundRead);
    }
  }

  @Autowired SameNoGateway sameNo;
  @Autowired TopUpCallbackService callback;
  @Autowired DepositAddressService addresses;
  @Autowired Customers customers;
  @Autowired Wallets wallets;
  @Autowired WithdrawalPayoutOps withdrawals;
  @Autowired KycService kyc;

  @Autowired
  @Qualifier("requestMappingHandlerMapping")
  RequestMappingHandlerMapping mappings;

  /** 必填的查询参数（不给就 400，等于没扫）：接口 → 查询串，{staff} {top} {ib} 换成造好的数据 */
  static final Map<String, String> QUERY = Map.of(
      "/api/admin/customers/handover-preview", "fromStaff={staff}",
      "/api/admin/ib/apply/preview", "customerId={top}",
      "/api/admin/ib/accounts", "ibId={ib}");

  final List<Long> logins = new ArrayList<>();
  final List<Long> ibCustomers = new ArrayList<>();
  final List<Long> fundTx = new ArrayList<>();
  /** B7-3：本用例插的恢复状态（pending = 0，不开闸门、只让核对页列单），收尾删掉 */
  boolean restoreSeeded;
  /** B7-5：本用例导入的孤儿付款（提现号、客户），收尾删掉 */
  String orphanRef;
  long orphanCustomer;
  final List<String> ibApps = new ArrayList<>();

  /**
   * 一个哨兵：名字（allow 按它细到"哪一个哨兵"）、同义写法（时刻有"T"和空格两种）、partial = 按"和原文连续相同超过 10 个字符"判
   * （地址只遮最后两位也算漏；合规的前 6 后 4 打码不算；#122 第 3 轮 🟡1）
   */
  record Sentinel(String name, List<String> alts, boolean partial) {
    static final int RUN = 11;

    /** 在正文里找到的那段原文，没有返回 null */
    String foundIn(String body) {
      for (String a : alts) {
        if (body.contains(a)) return a;
        if (partial) for (int i = 0; i + RUN <= a.length(); i++) if (body.contains(a.substring(i, i + RUN))) return a.substring(i, i + RUN) + "…";
      }
      return null;
    }
  }

  /** 造好的数据 */
  record Data(long cid, String no, long login, long login2, long top, String group, long withdrawal, long kycApp, long kycDoc, long kycApproval, long sales, long ibNode,
      long transfer, String ibNo, long roleId, String ibApp, String reviewer, List<String> decidedAt, String transferNo, long dupTransfer) {
    /** 权限点 → 哨兵；每个哨兵是一组同义写法（时刻有"T"和空格两种），出现任何一种都算 */
    Map<String, List<Sentinel>> sentinels() {
      Map<String, List<Sentinel>> m = new LinkedHashMap<>();
      m.put("KH-15", List.of(new Sentinel("登录号", List.of(String.valueOf(login)), false), new Sentinel("登录号2", List.of(String.valueOf(login2)), false),
          new Sentinel("组名", List.of(group), false)));
      m.put("KH-06", List.of(new Sentinel("完整地址", List.of(TRON_ADDRESS), true)));
      m.put("KH-05", List.of(new Sentinel("审核人", List.of(reviewer), false), new Sentinel("审核时刻", decidedAt, false)));
      return m;
    }
  }

  @BeforeEach
  void setUpTopUp() {
    now = clock;
    TOPUP.reset();
  }

  @AfterEach
  void cleanOwn() {
    for (Long l : logins) {
      jdbc.update("DELETE FROM mt_change WHERE login = ?", l);
      jdbc.update("DELETE FROM mt_account WHERE login = ?", l);
    }
    for (Long t : fundTx) jdbc.update("DELETE FROM fund_tx WHERE id = ?", t);
    if (restoreSeeded) jdbc.update("DELETE FROM restore_state");
    if (orphanRef != null) {
      jdbc.update("DELETE FROM recon_diff WHERE diff_type = 'RESTORE_ORPHAN_PAYOUT' AND ref_no = ?", orphanRef);
      jdbc.update("DELETE FROM restore_orphan_import WHERE file_name = 'ses.csv'");
      jdbc.update("DELETE FROM restriction WHERE customer_id = ? AND type = 'RESTORE_DIFF'", orphanCustomer);
    }
    for (String a : ibApps) jdbc.update("DELETE FROM ib_application WHERE order_no = ?", a);
    for (Long c : ibCustomers) {
      jdbc.update("UPDATE customer SET parent_ib_id = NULL WHERE parent_ib_id = ?", c);
      jdbc.update("DELETE FROM ib_node WHERE customer_id = ?", c);
    }
    now = Clock.systemUTC();
  }

  Data seed(Who sa, Who sl, Who slm) throws Exception {
    long team = body(post("/api/admin/teams", sa, Map.of("name", "ses-" + System.nanoTime(), "reason", "敏感字段行为扫描", "confirm", true))
        .andExpect(status().isOk())).get("id").asLong();
    for (Who m : List.of(sl, slm)) post("/api/admin/staff/" + m.id() + "/team", sa, Map.of("teamId", team, "reason", "敏感字段行为扫描", "confirm", true))
        .andExpect(status().isOk());

    long cid = newCustomer(sl);
    // 一个一级 IB（名下销售也是 sl），这位客户挂在它下面；另一位没有上级的客户（top）给"升级为 IB 预填"用（有上级的要上级先有方案）
    long ibc = newCustomer(sl);
    long ibNode = ibNode(ibc);
    jdbc.update("UPDATE customer SET parent_ib_id = ? WHERE id = ?", ibc, cid);
    long top = newCustomer(sl);
    addresses.address(cid, "TRC20");
    wallets.createBoth(cid);
    String deposit = jdbc.queryForObject("SELECT address FROM deposit_address WHERE customer_id = ? AND chain = 'TRC20'", String.class, cid);
    FakeTopUp.Callback cb = TOPUP.deposit("tron", deposit, "1000.00").orElseThrow();
    callback.handle(cb.body(), cb.headers());
    String no = jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, cid);

    long login = 960_000_000L + System.nanoTime() % 1_000_000;
    String group = "sesg" + (10_000_000 + System.nanoTime() % 89_000_000);
    jdbc.update("INSERT INTO mt_account (customer_id, login, group_name, leverage, status, synced_at) VALUES (?, ?, ?, 100, 'ACTIVE', NOW(3))", cid, login, group);
    jdbc.update("INSERT INTO mt_change (kind, login, field, before_value, after_value, source, severity, detected_at) VALUES ('LEVERAGE', ?, 'leverage', '100', '500', 'MT5', 'MEDIUM', ?)",
        login, LocalDateTime.of(2026, 12, 8, 8, 0));
    logins.add(login);
    long login2 = login + 1;
    jdbc.update("INSERT INTO mt_account (customer_id, login, group_name, leverage, status, synced_at) VALUES (?, ?, ?, 100, 'ACTIVE', NOW(3))", top, login2, group);
    logins.add(login2);

    // 钱包 → MT5 划转单（划转列表 / 详情带登录号）：照 ExternalIdLeakContractTest 直接插一张已完成的
    String w2m = "W2M-261209-" + (100_000 + System.nanoTime() % 899_999);
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, login, amount, wallet_kind, mt5_deal, server_day, created_at, updated_at)"
        + " VALUES (?, 'WALLET_TO_MT5', 'DONE', ?, ?, 100.00, 'MAIN', '9001', '2026-12-09', ?, ?)", w2m, cid, login, LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC),
        LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
    long transfer = jdbc.queryForObject("SELECT id FROM fund_tx WHERE tx_no = ?", Long.class, w2m);
    fundTx.add(transfer);
    // #342 审查 crm-review#69 🔴1："同单号多笔"待人工单（选一笔弹窗 GET /funds/transfers/{id}/same-no-deals 用它扫）：MT5 上同一单号两笔 100.00
    String dup = "W2M-261209-" + (100_000 + System.nanoTime() % 899_999);
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, login, amount, wallet_kind, sent_at_utc, reason, server_day, created_at, updated_at)"
        + " VALUES (?, 'WALLET_TO_MT5', 'MANUAL', ?, ?, 100.00, 'MAIN', ?, 'MT5 同单号多笔（2 笔：D1 100.00、D2 100.00）', '2026-12-09', ?, ?)", dup, cid, login,
        LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
    long dupTransfer = jdbc.queryForObject("SELECT id FROM fund_tx WHERE tx_no = ?", Long.class, dup);
    fundTx.add(dupTransfer);
    sameNo.byRemark.put(app.crm.common.docno.DocNo.mt5Comment(dup), List.of(Map.of("ticket", "91001", "action", 2, "profit", "100.00"),
        Map.of("ticket", "91002", "action", 2, "profit", "100.00")));

    long w = withdrawals.submit(cid, "TRC20", TRON_ADDRESS, new BigDecimal("100.00"), "ses-" + System.nanoTime()).id();
    // 第 7 批 B7-3：恢复核对页（只在有恢复记录时列单）——插一行恢复状态 + 一张待财务确认的出金（完整地址是哨兵），收尾删掉
    String fin = "WD-261209-" + (100_000 + System.nanoTime() % 899_999);
    LocalDateTime nowUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, to_chain, to_address, restore_check, restore_prev_status,"
        + " server_day, created_at, updated_at) VALUES (?, 'WITHDRAW', 'PENDING_FIN_CONFIRM', ?, 50.00, 'MAIN', 'TRC20', ?, 'PENDING_CHECK', 'PAYING', '2026-12-09', ?, ?)",
        fin, cid, TRON_ADDRESS, nowUtc, nowUtc);
    fundTx.add(jdbc.queryForObject("SELECT id FROM fund_tx WHERE tx_no = ?", Long.class, fin));
    if (jdbc.queryForObject("SELECT COUNT(*) FROM restore_state", Long.class) == 0) {
      jdbc.update("INSERT INTO restore_state (id, pending, restored_at_utc, restore_point_utc) VALUES (1, 0, ?, ?)", nowUtc, nowUtc.minusHours(2));
      restoreSeeded = true;
      // 第 7 批 B7-5：恢复后孤儿差异（差异页、恢复核对页的孤儿块都列它；说明里的收款地址是哨兵，只许打码）——照财务的做法导入一份付款清单
      orphanRef = "WD-SES-" + System.nanoTime();
      String csv = "withdrawal_no,merchant_ref,customer_id,chain,to_address,amount,status,created_at\n" + orphanRef + ",," + cid + ",tron," + TRON_ADDRESS
          + ",12.00,completed," + clock.instant().minus(Duration.ofMinutes(30)) + "\n";
      post("/api/admin/funds/restore-check/orphans/import", sa, Map.of("fileName", "ses.csv", "content", csv)).andExpect(status().isOk());
      orphanCustomer = cid;
    }

    Map<String, Kyc.Upload> files = new LinkedHashMap<>();
    for (String k : List.of("ID_FRONT", "ID_BACK")) {
      files.put(k, new Kyc.Upload(k, "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 9, 8, 7, (byte) k.length()}));
    }
    String docNo = "SE" + (10_000_000 + System.nanoTime() % 89_000_000);
    long app = kyc.submit(cid, KycSamples.of("ID_CARD", docNo, "2030-12-31", "1990-01-01", "TH", "TH", files), "198.51.100.7");
    long doc = jdbc.queryForObject("SELECT MIN(id) FROM kyc_doc WHERE application_id = ?", Long.class, app);
    long approval = jdbc.queryForObject("SELECT id FROM approval WHERE type = 'KYC' AND ref_id = ?", Long.class, String.valueOf(app));
    String reviewer = "SesRv" + (100_000 + System.nanoTime() % 899_999);
    Who k = who("cs", reviewer);
    post("/api/admin/approvals/" + approval + "/claim", k).andExpect(status().isOk());
    clock.set(clock.instant().plus(Duration.ofMinutes(7)).plusSeconds(13)); // 审核时刻拨到一个可识别的秒（不到 30 分钟，会话不过期）
    post("/api/admin/approvals/" + approval + "/approve", k).andExpect(status().isOk());
    LocalDateTime decided = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).withNano(0);
    List<String> decidedAt = List.of(decided.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME), decided.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
    long roleId = jdbc.queryForObject("SELECT id FROM role WHERE code = 'sl'", Long.class);
    // 升级为 IB 申请单（#122 第 3 轮 🟡3 纳入扫描）：申请"无上级客户"升级，主管 slm 是发起人（没有 KH-15，发起人看得到详情）。
    // 直接插一行（和 IbApplyRepo 的插入同列；走 POST /ib/apply 要先给上级应用方案、审批通过，IbApplyTeamScopeTest 那样，这里只要一张单子给详情扫）
    // 申请时刻和审核时刻错开：同一秒时申请列表的"申请时间"会撞上"审核时刻"哨兵（CI 7273c31 实测误报，不是泄露）
    LocalDateTime appAt = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).minusHours(1).minusMinutes(23).minusSeconds(37);
    String appNo = "APR-261209-" + (100_000 + System.nanoTime() % 899_999);
    jdbc.update("INSERT INTO ib_application (order_no, request_id, status, customer_id, source, initiator_staff_id, parent_ib_id, plan_id, draft_json, rev, reason,"
        + " created_at, updated_at) VALUES (?, NULL, 'PENDING', ?, 'ADMIN', ?, NULL, 0, '{\"rows\": [], \"members\": []}', 1, '敏感字段行为扫描', ?, ?)",
        appNo, top, slm.id(), appAt, appAt);
    ibApps.add(appNo);
    // 自检：扫描自己造的、自带时刻的行不得和"审核时刻"哨兵同一秒（哨兵要能唯一指向审核时刻，撞值会误报或掩盖）
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ib_application WHERE order_no = ? AND (DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s') = ?"
        + " OR DATE_FORMAT(updated_at, '%Y-%m-%d %H:%i:%s') = ?)", Long.class, appNo, decidedAt.get(1), decidedAt.get(1))).as("申请单时刻撞审核时刻哨兵").isZero();
    return new Data(cid, no, login, login2, top, group, w, app, doc, approval, sl.id(), ibNode, transfer, noOf(ibc), roleId, appNo, reviewer, decidedAt, w2m, dupTransfer);
  }

  long newCustomer(Who sales) {
    String email = "ses-" + System.nanoTime() + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "TH", "Budi", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 1, 3, 0)));
    customers.markEmailVerified(id, LocalDateTime.of(2026, 12, 1, 3, 0));
    jdbc.update("UPDATE customer SET status = 'ACTIVE', sales_id = ? WHERE id = ?", sales.id(), id);
    return id;
  }

  long ibNode(long customerId) {
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (?,NULL,1,NULL,'ACTIVE',?,?)",
        customerId, LocalDateTime.of(2026, 12, 2, 3, 0), LocalDateTime.of(2026, 12, 2, 3, 0));
    ibCustomers.add(customerId);
    return jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id = ?", Long.class, customerId);
  }

  String noOf(long customerId) {
    return jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, customerId);
  }

  /**
   * 路径变量用造好的数据填：按"前一段路径 + 变量名"认（新加的子路径，比如 /withdrawals/{id}/xxx，自动填上）；填不了返回 null（要登记 unscanned）
   */
  static String fill(String route, Data d) {
    Map<String, String> v = Map.ofEntries(
        Map.entry("customers/{id}", String.valueOf(d.cid())), Map.entry("customers/{customerId}", String.valueOf(d.cid())),
        Map.entry("funds/withdrawals/{id}", String.valueOf(d.withdrawal())),
        Map.entry("funds/ledger/{id}", String.valueOf(d.withdrawal())), // crm-funds-list#1 全部流水详情：用出金单（带完整地址，哨兵）
        Map.entry("funds/transfers/{id}", String.valueOf(d.transfer())), Map.entry("transfers/{txId}", String.valueOf(d.transfer())),
        Map.entry("no/{txNo}", d.transferNo()), /* crm-a-batch#2 客户档案划转按单号看详情 */ Map.entry("approvals/{id}", String.valueOf(d.kycApproval())),
        Map.entry("staff/{id}", String.valueOf(d.sales())), Map.entry("kyc/{applicationId}", String.valueOf(d.kycApp())),
        Map.entry("doc/{docId}", String.valueOf(d.kycDoc())), Map.entry("accounts/{login}", String.valueOf(d.login())), Map.entry("ib/{customerNo}", d.ibNo()),
        Map.entry("roles/{id}", String.valueOf(d.roleId())), Map.entry("mail-templates/{key}", "STAFF_INVITE"),
        Map.entry("applications/{no}", d.ibApp()),
        Map.entry("deals/{deal}", "1")); // crm-sim-console#2 查看某笔成交：只回模拟器给的成交摘要（登录号、品种、手数、盈亏），没有客户资料；模拟器没起也回 200 + 说明
    String[] seg = route.split("/");
    StringBuilder out = new StringBuilder();
    for (int i = 1; i < seg.length; i++) {
      String x = seg[i];
      if (x.startsWith("{")) {
        String two = i >= 2 ? v.get(seg[i - 2] + "/" + seg[i - 1] + "/" + x) : null; // 先认两段（funds/withdrawals 和 commission/withdrawals 不同）
        x = two != null ? two : v.get(seg[i - 1] + "/" + x);
        if (x == null) return null;
      }
      out.append('/').append(x);
    }
    String p = out.toString();
    // #342 审查 crm-review#69 🔴1：选一笔弹窗只对"同单号多笔"待人工单给 2xx，换成造好的那张
    if (route.equals("/api/admin/funds/transfers/{id}/same-no-deals")) p = p.replaceFirst("/transfers/\\d+/", "/transfers/" + d.dupTransfer() + "/");
    String q = QUERY.get(route);
    if (q == null) return p;
    return p + "?" + q.replace("{staff}", String.valueOf(d.sales())).replace("{top}", String.valueOf(d.top()))
        .replace("{ib}", String.valueOf(d.ibNode()));
  }

  List<String> adminGets() {
    Set<String> out = new TreeSet<>();
    for (RequestMappingInfo info : mappings.getHandlerMethods().keySet()) {
      Set<RequestMethod> ms = info.getMethodsCondition().getMethods();
      if (!(ms.isEmpty() || ms.contains(RequestMethod.GET))) continue;
      for (String p : info.getPatternValues()) if (p.equals("/api/admin") || p.startsWith("/api/admin/")) out.add(p);
    }
    return new ArrayList<>(out);
  }

  MockHttpServletResponse raw(String path, Who by) throws Exception {
    return mvc.perform(get(path).with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    }).cookie(by.c())).andReturn().getResponse();
  }

  Set<String> perms(Who w) throws Exception {
    Set<String> out = new TreeSet<>();
    for (JsonNode p : getOk("/api/admin/me", w).get("perms")) out.add(p.asString());
    return out;
  }

  static JsonNode registry() throws Exception {
    return JSON.readTree(REGISTRY.toFile()); // 本类写了 crm.ops.token-file，OpsTokenFileIsolationTest 把"同一文件提到 token-file 又用 Files.read…"当成读令牌；这里读的是登记表，不是令牌
  }

  /** 扫出来的问题（纯函数，反例在 {@link #扫描自测}）：正文里出现该权限点的哨兵原文、又没登记 allow */
  static List<String> leaks(String role, String perm, String route, String body, List<Sentinel> sentinels, JsonNode allow) {
    List<String> out = new ArrayList<>();
    for (Sentinel s : sentinels) {
      String hit = s.foundIn(body);
      if (hit == null) continue;
      // allow 细到"角色 权限点 接口 哪一个哨兵"（#122 第 3 轮 🔴1：按接口整类放行会把同一权限点的别的哨兵一起放掉）
      String key = role + " " + perm + " GET " + route + " " + s.name();
      if (allow != null && allow.hasNonNull(key)) continue;
      out.add(key + "：返回里有「" + hit + "」——缺 " + perm + " 不该看到；按权限点收起，或者在 sensitive-exit-scan.json 的 allow 里写明这个角色本就有权看这一项的理由");
    }
    return out;
  }

  @Test
  @DisplayName("#122 R2 行为扫描：全部后台 GET 接口，缺 KH-15 / KH-06 / KH-05 的预置角色调用，整份返回里没有对应的哨兵原文（交易账号登录号和组名、完整出金地址、KYC 审核人和审核时刻）")
  void 缺权限点的角色在任何GET接口里都看不到哨兵值() throws Exception {
    Who sa = who("sa", "超管");
    Who sl = who("sl", "销售S");
    Who slm = who("slm", "主管M");
    Data d = seed(sa, sl, slm);
    sa = relogin(sa);
    sl = relogin(sl);
    slm = relogin(slm);
    JsonNode reg = registry();
    JsonNode unscanned = reg.get("unscanned");
    JsonNode allow = reg.get("allow");

    List<String> routes = adminGets();
    assertThat(routes.size()).as("路由表取到了后台 GET 接口").isGreaterThan(60);
    List<String> problems = new ArrayList<>();
    for (var it = unscanned.propertyNames().iterator(); it.hasNext();) {
      String k = it.next();
      if (!routes.contains(k.replaceFirst("^GET ", ""))) problems.add("unscanned 里的 " + k + " 不是现有的后台 GET 接口——删掉这一行");
      if (unscanned.get(k).asString().length() < 10) problems.add("unscanned 里的 " + k + " 理由不足 10 个字");
    }
    for (var it = allow.propertyNames().iterator(); it.hasNext();) {
      String k = it.next();
      if (allow.get(k).asString().length() < 10) problems.add("allow 里的 " + k + " 理由不足 10 个字");
    }

    Map<String, String> paths = new TreeMap<>();
    for (String r : routes) {
      boolean skipped = unscanned.has("GET " + r);
      String p = fill(r, d);
      if (p == null && !skipped) problems.add("GET " + r + "：路径变量填不了——在 fill() 里用造好的数据填，或者登记进 unscanned 写理由");
      // 没有路径变量的也可以登记 unscanned（必填的查询参数造不出来）；有路径变量、已经填得了的要从 unscanned 删掉
      if (p != null && skipped && r.contains("{")) problems.add("GET " + r + "：已经填得了，从 unscanned 里删掉（只许变短）");
      if (p != null && !skipped) paths.put(r, p);
    }

    // 超管：每个接口 200，合起来看得到全部哨兵值
    StringBuilder all = new StringBuilder();
    for (var e : paths.entrySet()) {
      MockHttpServletResponse res = raw(e.getValue(), sa);
      if (res.getStatus() / 100 != 2) problems.add("超管调 GET " + e.getKey() + " 不是 2xx（" + res.getStatus() + " " + res.getContentAsString().substring(0, Math.min(200, res.getContentAsString().length())) + "）——参数没填对等于没扫：补 QUERY / fill，或者登记 unscanned");
      all.append(res.getContentAsString()).append('\n');
    }
    for (var e : d.sentinels().entrySet()) {
      for (Sentinel s : e.getValue()) {
        if (s.alts().stream().noneMatch(all.toString()::contains)) problems.add("超管把全部接口调一遍也没看到哨兵「" + s.name() + " " + s.alts() + "」（" + e.getKey() + "）——数据没造对，扫描是空的");
      }
    }

    // 每个预置角色（超管除外），缺哪个权限点就查哪个
    int checked = 0;
    for (String role : List.of("cs", "op", "fn", "rk", "sl", "slm")) {
      Who w = switch (role) {
        case "sl" -> sl;
        case "slm" -> slm;
        default -> who(role, "扫描" + role);
      };
      Set<String> has = perms(w);
      for (String perm : PERMS) {
        if (has.contains(perm)) continue;
        checked++;
        for (var e : paths.entrySet()) {
          MockHttpServletResponse res = raw(e.getValue(), w);
          problems.addAll(leaks(role, perm, e.getKey(), res.getContentAsString(), d.sentinels().get(perm), allow));
        }
      }
    }
    assertThat(checked).as("至少查了 slm 缺 KH-15、sl 缺 KH-06 和 KH-05").isGreaterThanOrEqualTo(3);
    assertThat(problems).isEmpty();
  }

  @Test
  @DisplayName("#122 R2 行为扫描自测：原文出现就报、登记了 allow 不报（只放登记的那一个哨兵）、打码（前 6 后 4）不报、部分打码（和原文连续相同超过 10 位）照报")
  void 扫描自测() throws Exception {
    JsonNode allow = JSON.readTree("{\"op KH-06 GET /api/admin/x 完整地址\": \"这个角色本就有权看完整地址\", \"op KH-05 GET /api/admin/c 审核时刻\": \"概况里的认证时刻待产品定\"}");
    List<Sentinel> addr = List.of(new Sentinel("完整地址", List.of(TRON_ADDRESS), true));
    List<Sentinel> k15 = List.of(new Sentinel("登录号", List.of("960123456"), false), new Sentinel("组名", List.of("sesg1"), false));
    List<Sentinel> k05 = List.of(new Sentinel("审核人", List.of("SesRv123456"), false), new Sentinel("审核时刻", List.of("2026-12-09T08:07:13"), false));
    String masked = TRON_ADDRESS.substring(0, 6) + "…" + TRON_ADDRESS.substring(TRON_ADDRESS.length() - 4);
    assertThat(leaks("sl", "KH-06", "/api/admin/y", "{\"address\":\"" + TRON_ADDRESS + "\"}", addr, allow)).singleElement().asString()
        .contains("sl KH-06 GET /api/admin/y");
    assertThat(leaks("sl", "KH-06", "/api/admin/y", "{\"raw\":\"{\\\"to\\\":\\\"" + TRON_ADDRESS + "\\\"}\"}", addr, allow)).hasSize(1);
    assertThat(leaks("op", "KH-06", "/api/admin/x", TRON_ADDRESS, addr, allow)).isEmpty();
    assertThat(leaks("sl", "KH-06", "/api/admin/y", "{\"address\":\"" + masked + "\"}", addr, allow)).isEmpty();
    assertThat(leaks("slm", "KH-15", "/api/admin/y", "{\"mt5Login\":960123456}", k15, allow)).hasSize(1);
    assertThat(leaks("slm", "KH-15", "/api/admin/y", "{\"g\":[\"sesg1\"]}", k15, allow)).hasSize(1);
    // 🔴1：allow 只放审核时刻，同一接口出现审核人照样报
    assertThat(leaks("op", "KH-05", "/api/admin/c", "{\"kycVerifiedAt\":\"2026-12-09T08:07:13\"}", k05, allow)).isEmpty();
    assertThat(leaks("op", "KH-05", "/api/admin/c", "{\"kycVerifiedAt\":\"2026-12-09T08:07:13\",\"rv\":\"SesRv123456\"}", k05, allow)).singleElement().asString()
        .contains("op KH-05 GET /api/admin/c 审核人");
    assertThat(leaks("op", "KH-06", "/api/admin/x", "{\"loginHint\":960123456}", addr, allow)).isEmpty();
    // 🟡1：只遮最后两位、只遮中间一个字符的前后段（各 > 10 位）都算漏；前 6 后 4 合规打码不算
    String last2 = TRON_ADDRESS.substring(0, TRON_ADDRESS.length() - 2) + "**";
    assertThat(leaks("sl", "KH-06", "/api/admin/y", "{\"address\":\"" + last2 + "\"}", addr, allow)).hasSize(1);
    String mid = TRON_ADDRESS.substring(0, 12) + "*" + TRON_ADDRESS.substring(13);
    assertThat(leaks("sl", "KH-06", "/api/admin/y", "{\"address\":\"" + mid + "\"}", addr, allow)).hasSize(1);
    String first10 = TRON_ADDRESS.substring(0, 10) + "…" + TRON_ADDRESS.substring(TRON_ADDRESS.length() - 10);
    assertThat(leaks("sl", "KH-06", "/api/admin/y", "{\"address\":\"" + first10 + "\"}", addr, allow)).as("前 10 后 10 各不超过 10 位，不算").isEmpty();
  }
}
