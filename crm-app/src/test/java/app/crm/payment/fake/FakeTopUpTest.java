package app.crm.payment.fake;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.payment.topup.TopUpSigner;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 假 TopUP 的各种情形（技术方案 5.8、12.4）。真实 TopUP 的行为以 TopUP 文档为准，这里测假 TopUP 自己说到做到。 */
class FakeTopUpTest {
  static final String KEY = "test-key";
  static final String SECRET = "test-secret-only-for-ci";
  static final String TO = "T" + "1".repeat(33);
  FakeTopUp t;
  final HttpClient http = HttpClient.newHttpClient();
  final List<FakeTopUp.Callback> got = new ArrayList<>();

  @BeforeEach
  void start() {
    t = new FakeTopUp(KEY, SECRET).start();
    t.onCallback = got::add;
  }

  @AfterEach
  void stop() {
    t.close();
  }

  HttpResponse<String> call(String method, String pathAndQuery, String body, String ts) throws Exception {
    String b = body == null ? "" : body;
    String sig = TopUpSigner.signRequest(SECRET, ts, method, pathAndQuery, b);
    var req = HttpRequest.newBuilder(URI.create(t.baseUrl() + pathAndQuery)).header("X-TopUP-Key", KEY).header("X-TopUP-Timestamp", ts)
        .header("X-TopUP-Signature", sig).header("Content-Type", "application/json");
    if (method.equals("POST")) req.header("Idempotency-Key", "k-" + UUID.randomUUID()).POST(HttpRequest.BodyPublishers.ofString(b));
    else req.GET();
    return http.send(req.build(), HttpResponse.BodyHandlers.ofString());
  }

  HttpResponse<String> call(String method, String pathAndQuery, String body) throws Exception {
    return call(method, pathAndQuery, body, String.valueOf(Instant.now().getEpochSecond()));
  }

  HttpResponse<String> payout(String ref, String amount) throws Exception {
    return call("POST", "/api/v1/withdrawals", "{\"kind\":\"payout\",\"chain\":\"tron\",\"to\":\"" + TO + "\",\"amount\":\"" + amount
        + "\",\"merchant_ref\":\"" + ref + "\"}");
  }

  @Test
  void TG1两种模式_重复单号和按单号查() throws Exception {
    assertThat(payout("WDR-261209-000001", "10").statusCode()).isEqualTo(200);
    // 未上线：同一个商户单号又建了一笔，也不能按单号查
    assertThat(payout("WDR-261209-000001", "10").statusCode()).isEqualTo(200);
    assertThat(call("GET", "/api/v1/withdrawals?merchant_ref=WDR-261209-000001", null).statusCode()).isEqualTo(422);
    t.tg1 = true;
    var dup = payout("WDR-261209-000001", "10");
    assertThat(dup.statusCode()).isEqualTo(409);
    assertThat(dup.body()).contains("duplicate_merchant_ref").contains("WD-");
    assertThat(call("GET", "/api/v1/withdrawals?merchant_ref=WDR-261209-000001", null).statusCode()).isEqualTo(200);
  }

  @Test
  void 正在处理回409_request_in_progress() throws Exception {
    t.inProgressRefs.add("WDR-261209-000002");
    var r = payout("WDR-261209-000002", "10");
    assertThat(r.statusCode()).isEqualTo(409);
    assertThat(r.body()).contains("request_in_progress");
  }

  @Test
  void 余额不足_超每天上限_被拒占不占单号两种() throws Exception {
    t.tg1 = true;
    t.available = new BigDecimal("50");
    assertThat(payout("WDR-261209-000003", "60").body()).contains("insufficient_balance");
    assertThat(payout("WDR-261209-000003", "40").statusCode()).as("默认：被拒的不占单号").isEqualTo(200);
    t.available = new BigDecimal("1000");
    t.dailyLimit = new BigDecimal("100");
    t.rejectedOccupiesRef = true;
    assertThat(payout("WDR-261209-000004", "70").body()).contains("daily_limit_exceeded");
    var again = payout("WDR-261209-000004", "10");
    assertThat(again.statusCode()).as("打开开关：被拒的也占单号").isEqualTo(409);
    assertThat(again.body()).contains("duplicate_merchant_ref").contains("\"withdrawal_no\":null");
  }

  @Test
  void 大额进人工审核() throws Exception {
    t.reviewThreshold = new BigDecimal("5000");
    assertThat(payout("WDR-261209-000005", "5000").body()).contains("\"status\":\"reviewing\"");
    assertThat(payout("WDR-261209-000006", "4999.99").body()).contains("\"status\":\"pending\"");
  }

  @Test
  void 超时_签名错_时间戳偏差() throws Exception {
    assertThat(call("GET", "/api/v1/balance", null, String.valueOf(Instant.now().getEpochSecond() - 301)).body()).contains("timestamp_expired");
    var req = HttpRequest.newBuilder(URI.create(t.baseUrl() + "/api/v1/balance")).header("X-TopUP-Key", KEY)
        .header("X-TopUP-Timestamp", String.valueOf(Instant.now().getEpochSecond())).header("X-TopUP-Signature", "00").GET().build();
    assertThat(http.send(req, HttpResponse.BodyHandlers.ofString()).body()).contains("invalid_signature");
    t.delayMs = 300;
    var slow = HttpRequest.newBuilder(URI.create(t.baseUrl() + "/api/v1/balance")).timeout(java.time.Duration.ofMillis(100)).GET().build();
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> http.send(slow, HttpResponse.BodyHandlers.ofString()))
        .isInstanceOf(java.net.http.HttpTimeoutException.class);
  }

  @Test
  void 回调_重复_同事件号金额不同_签名错_时间戳偏差_丢失_冲正() throws Exception {
    call("POST", "/api/v1/orders", "{\"customer_id\":\"C1\",\"chain\":\"tron\"}");
    String addr = t.address("C1", "tron").orElseThrow();
    var cb = t.deposit("tron", addr, "100.123456").orElseThrow();
    assertThat(got).hasSize(1);
    var again = t.redeliver(cb);
    assertThat(again.eventId()).isEqualTo(cb.eventId());
    var other = t.sameEventOtherAmount(cb, "90");
    assertThat(other.eventId()).isEqualTo(cb.eventId());
    assertThat(other.body()).contains("\"amount\":\"90\"");
    assertThat(got).hasSize(3);
    for (var c : got) assertThat(TopUpSigner.same(TopUpSigner.signCallback(SECRET, c.headers().get("X-TopUP-Timestamp"), c.body()),
        c.headers().get("X-TopUP-Signature"))).isTrue();
    var bad = t.badSignature(cb);
    assertThat(TopUpSigner.same(TopUpSigner.signCallback(SECRET, bad.headers().get("X-TopUP-Timestamp"), bad.body()),
        bad.headers().get("X-TopUP-Signature"))).isFalse();
    assertThat(t.signedAt(cb, 1).headers().get("X-TopUP-Timestamp")).isEqualTo("1");
    t.dropNextCallbacks.set(1);
    t.deposit("tron", addr, "5");
    assertThat(got).hasSize(3);
    assertThat(t.lost).hasSize(1);
    var rev = t.reverseDeposit(t.deposits.get(0), "chain_reorg");
    assertThat(rev.type()).isEqualTo("deposit.reversed");
    assertThat(got).hasSize(4);
  }

  @Test
  void TG2两种模式_按客户查或按时间段查() throws Exception {
    call("POST", "/api/v1/orders", "{\"customer_id\":\"C2\",\"chain\":\"tron\"}");
    t.deposit("tron", t.address("C2", "tron").orElseThrow(), "20");
    assertThat(call("GET", "/api/v1/deposits", null).statusCode()).isEqualTo(422);
    assertThat(call("GET", "/api/v1/deposits?customer_id=C2", null).body()).contains("\"customer_id\":\"C2\"");
    t.tg2 = true;
    var since = Instant.now().minusSeconds(60).toString();
    assertThat(call("GET", "/api/v1/deposits?since=" + since, null).body()).contains("\"customer_id\":\"C2\"");
  }
}
