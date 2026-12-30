package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * crm-proto-gap-2 H6（原型 customers）：后台客户列表的统计卡 今日新增 / 已入金 / 钱包余额合计、列 MT5 账号数 / 钱包余额、筛选 来源 / 国家 / 上级 IB。
 * 主流程：运营打开客户列表 → 统计卡和下面明细逐行加起来一样（今日新增按服务器日；已入金 = 有到账入金的人数；钱包余额 = 主钱包）→ 按来源 / 国家 / 上级 IB 筛，
 * 统计跟着变、仍等于明细。数据范围：销售（名下）只看自己名下的客户，统计也只算名下。坏筛选 400 BAD_FILTER。
 * 造的客户国家都用不存在的代码 {@code QZ}，和别的类留下的客户隔开；类结束按 {@code TestRows} 删干净。
 */
class CustomerListStatsTest extends AdminTestSupport {
  private static final AtomicLong SEQ = new AtomicLong(System.nanoTime() % 1_000_000_000L);
  private static final String IP = "203.0.113.61";
  static app.crm.arch.LeftoverRowsGuard.Marks marks;

  @BeforeAll
  static void markRows() {
    marks = app.crm.arch.TestRows.mark();
  }

  @AfterAll
  static void deleteRows() {
    app.crm.arch.TestRows.deleteSince(marks);
  }

  record Cust(long id, String no) {}

  Cust customer(String source, String country, Long salesId, Long parentCustomerId, LocalDateTime createdUtc) {
    String no = "QZ" + SEQ.incrementAndGet();
    String email = no.toLowerCase() + "@example.test";
    jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, sales_id, parent_ib_id, ref_source,"
        + " created_at, updated_at) VALUES (?,?,?,?, 'x', ?, 'ACTIVE', ?, ?, ?, ?, ?)", no, email, email, "统计" + no, country, salesId, parentCustomerId, source,
        createdUtc, createdUtc);
    return new Cust(jdbc.queryForObject("SELECT id FROM customer WHERE customer_no = ?", Long.class, no), no);
  }

  void deposit(Cust c, String status, String amount) {
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, provider, to_chain, created_at, updated_at)"
        + " VALUES (?, 'DEPOSIT', ?, ?, ?, 'TOPUP', 'TRC20', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", "QZD" + SEQ.incrementAndGet(), status, c.id(), new BigDecimal(amount));
  }

  void wallet(Cust c, String kind, String balance) {
    jdbc.update("INSERT INTO wallet (customer_id, kind, balance, frozen, debt, created_at, updated_at) VALUES (?, ?, ?, 0, 0, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))",
        c.id(), kind, new BigDecimal(balance));
  }

  void account(Cust c, String status) {
    long login = 8_800_000_000L + SEQ.incrementAndGet() % 100_000_000L;
    jdbc.update("INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, synced_at) VALUES (?, ?, 'real\\\\qz', 100, 0, 0, ?, UTC_TIMESTAMP(3))",
        login, c.id(), status);
  }

  JsonNode list(Cookie who, String params) throws Exception {
    return body(getAs("/api/admin/customers?size=50&country=QZ" + params, IP, who).andExpect(status().isOk()));
  }

  static List<String> nos(JsonNode page) {
    List<String> out = new ArrayList<>();
    for (JsonNode r : page.get("items")) out.add(r.get("customerNo").asString());
    return out;
  }

  /** 统计 = 明细逐行加：总数 = 行数，今日新增 = 注册在服务器今天的行，已入金 = 有到账入金的行，钱包余额合计 = 每行钱包余额加 */
  void statsMatchRows(JsonNode page, List<String> todayNos, List<String> fundedNos, String label) {
    JsonNode items = page.get("items");
    assertThat(page.get("next").isNull()).as(label + "：一页装得下").isTrue();
    assertThat(page.get("total").asLong()).as(label + "：总数 = 行数").isEqualTo(items.size());
    BigDecimal sum = BigDecimal.ZERO;
    long today = 0;
    long funded = 0;
    for (JsonNode r : items) {
      sum = sum.add(new BigDecimal(r.get("walletBalance").asString()));
      if (todayNos.contains(r.get("customerNo").asString())) today++;
      if (fundedNos.contains(r.get("customerNo").asString())) funded++;
    }
    JsonNode s = page.get("stats");
    assertThat(s.get("todayNew").asLong()).as(label + "：今日新增 = 明细里今天注册的").isEqualTo(today);
    assertThat(s.get("funded").asLong()).as(label + "：已入金 = 明细里有到账入金的").isEqualTo(funded);
    assertThat(new BigDecimal(s.get("walletSum").asString())).as(label + "：钱包余额合计 = 明细逐行加").isEqualByComparingTo(sum);
  }

  @Test
  @DisplayName("crm-proto-gap-2 H6 后台客户列表：统计卡今日新增（服务器日）/ 已入金 / 钱包余额合计 = 明细逐行加；列 MT5 账号数、钱包余额（主钱包）；按来源 / 国家 / 上级 IB 筛；"
      + "销售只看名下、统计只算名下；坏筛选 400")
  void 统计和筛选() throws Exception {
    Cookie sa = login(staff("sa", "统计超管"), IP);
    Staff zhang = staff("sl", "统计张三");
    // 时钟 T0 = 2026-12-09 08:00 UTC = 服务器 10:00（冬令时 +2），服务器今天从 2026-12-08 22:00 UTC 开始
    LocalDateTime now = LocalDateTime.ofInstant(T0, ZoneOffset.UTC);
    LocalDateTime dayStart = LocalDateTime.of(2026, 12, 8, 22, 0);
    Cust ib = customer("NATURAL", "QZ", null, null, now.minusDays(40));
    Cust a = customer("PROMO_CODE", "QZ", zhang.id(), ib.id(), now.minusHours(1)); // 今天；入金到账；钱包 100.50；两个账号（一个被禁用也算）
    Cust b = customer("NATURAL", "QZ", zhang.id(), null, dayStart.minusMinutes(1)); // 服务器昨天最后一分钟：不算今日新增；入金已冲正：不算已入金
    Cust c = customer("PROMO_LINK", "QZ", null, ib.id(), dayStart); // 服务器今天第一刻：算今日新增；入金 DONE（手工入账完成）算已入金；没有钱包行 = 0.00
    Cust other = customer("PROMO_CODE", "QY", zhang.id(), ib.id(), now.minusHours(1)); // 别的国家：按国家 QZ 筛时不在
    deposit(a, "RECEIVED", "100.50");
    deposit(a, "RECEIVED", "20.00");
    deposit(b, "REVERSED", "50.00");
    deposit(c, "DONE", "10.00");
    deposit(other, "RECEIVED", "5.00");
    wallet(a, "MAIN", "100.50");
    wallet(a, "COMMISSION", "7.00");
    wallet(b, "MAIN", "0.25");
    wallet(ib, "MAIN", "3.00");
    account(a, "ACTIVE");
    account(a, "DISABLED");
    account(c, "ACTIVE");

    List<String> todayNos = List.of(a.no(), c.no(), other.no());
    List<String> fundedNos = List.of(a.no(), c.no(), other.no());

    // ① 超管：全部 QZ 客户 4 个；统计 = 明细逐行加
    JsonNode all = list(sa, "");
    assertThat(nos(all)).containsExactlyInAnyOrder(ib.no(), a.no(), b.no(), c.no());
    statsMatchRows(all, todayNos, fundedNos, "全部");
    assertThat(all.get("stats").get("todayNew").asLong()).isEqualTo(2);
    assertThat(all.get("stats").get("funded").asLong()).isEqualTo(2);
    assertThat(all.get("stats").get("walletSum").asString()).isEqualTo("103.75");
    for (JsonNode r : all.get("items")) {
      String no = r.get("customerNo").asString();
      long accounts = no.equals(a.no()) ? 2 : no.equals(c.no()) ? 1 : 0;
      String bal = no.equals(a.no()) ? "100.50" : no.equals(b.no()) ? "0.25" : no.equals(ib.no()) ? "3.00" : "0.00";
      assertThat(r.get("mtAccounts").asLong()).as(no + " 的 MT5 账号数").isEqualTo(accounts);
      assertThat(r.get("walletBalance").asString()).as(no + " 的钱包余额（主钱包，不含佣金钱包）").isEqualTo(bal);
    }

    // ② 按来源、上级 IB、国家（小写也认）筛：统计跟着变，仍等于明细
    JsonNode bySource = list(sa, "&source=PROMO_CODE");
    assertThat(nos(bySource)).containsExactly(a.no());
    statsMatchRows(bySource, todayNos, fundedNos, "来源 = 推广码");
    JsonNode byParent = list(sa, "&parentIb=" + ib.no());
    assertThat(nos(byParent)).containsExactlyInAnyOrder(a.no(), c.no());
    statsMatchRows(byParent, todayNos, fundedNos, "上级 IB");
    assertThat(byParent.get("stats").get("walletSum").asString()).isEqualTo("100.50");
    JsonNode combo = list(sa, "&parentIb=" + ib.no() + "&source=PROMO_LINK");
    assertThat(nos(combo)).containsExactly(c.no());
    statsMatchRows(combo, todayNos, fundedNos, "上级 IB + 来源");
    JsonNode lower = body(getAs("/api/admin/customers?size=50&country=qy", IP, sa).andExpect(status().isOk()));
    assertThat(nos(lower)).containsExactly(other.no());
    JsonNode none = list(sa, "&parentIb=NOPE" + SEQ.incrementAndGet());
    assertThat(none.get("total").asLong()).isZero();
    assertThat(none.get("stats").get("walletSum").asString()).isEqualTo("0.00");
    // 空白 = 不筛
    assertThat(list(sa, "&source=&parentIb= ").get("total").asLong()).isEqualTo(4);

    // ③ 销售（名下）：只看到自己名下的 a、b；统计也只算这两个
    Cookie zc = login(zhang, IP);
    JsonNode own = list(zc, "");
    assertThat(nos(own)).containsExactlyInAnyOrder(a.no(), b.no());
    statsMatchRows(own, todayNos, fundedNos, "销售名下");
    assertThat(own.get("stats").get("todayNew").asLong()).isEqualTo(1);
    assertThat(own.get("stats").get("walletSum").asString()).isEqualTo("100.75");
    assertThat(nos(list(zc, "&parentIb=" + ib.no()))).as("按上级 IB 筛也只在名下里找").containsExactly(a.no());

    // ④ 坏筛选：400 BAD_FILTER
    for (String bad : List.of("&source=promo_code", "&source=IB", "&country=Q", "&country=QZZ", "&country=中国", "&parentIb=" + "X".repeat(33))) {
      getAs("/api/admin/customers?size=50" + bad, IP, sa).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("BAD_FILTER"));
    }
  }

  @Test
  @DisplayName("crm-proto-gap-2 新 13：客户列表筛\"填了无效推广码\"只列记了无效码的（和国家、数据范围一起筛）；档案回填的原文和原因；badPromo=false 和不带一样")
  void 填了无效推广码() throws Exception {
    Cookie sa = login(staff("sa", "无效码超管"), IP);
    Staff zhang = staff("sl", "无效码张三");
    // 国家用 QW：和上面"统计和筛选"（QZ、按整个国家数行）分开，互不干扰
    LocalDateTime now = LocalDateTime.ofInstant(T0, ZoneOffset.UTC);
    Cust bad = customer("NATURAL", "QW", zhang.id(), null, now.minusHours(2));
    Cust badOther = customer("NATURAL", "QW", null, null, now.minusHours(2)); // 不是张三名下
    Cust good = customer("PROMO_CODE", "QW", zhang.id(), null, now.minusHours(2));
    jdbc.update("UPDATE customer SET bad_promo_code = ?, bad_promo_reason = 'NOT_FOUND' WHERE id = ?", "ib0000ffff", bad.id());
    jdbc.update("UPDATE customer SET bad_promo_code = ?, bad_promo_reason = 'BAD_FORMAT' WHERE id = ?", "ＩＢ１２", badOther.id());

    List<String> only = nos(listQw(sa, "&badPromo=true"));
    assertThat(only).contains(bad.no(), badOther.no()).doesNotContain(good.no());
    assertThat(nos(listQw(sa, "&badPromo=false"))).contains(bad.no(), badOther.no(), good.no());
    assertThat(nos(listQw(sa, ""))).contains(good.no());
    // 销售只看名下：只剩自己名下那位
    Cookie zc = login(zhang, IP);
    assertThat(nos(listQw(zc, "&badPromo=true"))).contains(bad.no()).doesNotContain(badOther.no(), good.no());

    JsonNode d = body(getAs("/api/admin/customers/" + bad.id(), IP, sa).andExpect(status().isOk()));
    assertThat(d.get("badPromoCode").asString()).isEqualTo("ib0000ffff");
    assertThat(d.get("badPromoReason").asString()).isEqualTo("NOT_FOUND");
    JsonNode g = body(getAs("/api/admin/customers/" + good.id(), IP, sa).andExpect(status().isOk()));
    assertThat(g.get("badPromoCode").isNull()).isTrue();
    assertThat(g.get("badPromoReason").isNull()).isTrue();
  }

  JsonNode listQw(Cookie who, String params) throws Exception {
    return body(getAs("/api/admin/customers?size=50&country=QW" + params, IP, who).andExpect(status().isOk()));
  }
}
