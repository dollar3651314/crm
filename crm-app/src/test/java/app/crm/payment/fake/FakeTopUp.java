package app.crm.payment.fake;

import app.crm.payment.topup.TopUpSigner;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 假 TopUP：<b>放在测试代码里，不进 crm-app 的生产 jar</b>（运维安全审查 🟡6）；第 3 批要在测试环境里跑时，拆成和 mt5-sim 一样的独立替身服务。本机起一个 HTTP 服务，按 TopUP 开放 API 的签名和字段回应（TopUP {@code staging} 的 {@code server/pay/api-v1.js}、{@code ops.js}、
 * {@code core.js}、{@code callbacks.js}，代码走查）。后端测试和端到端测试（profile e2e）用它代替真的 TopUP，不连任何外部服务。
 * <ul>
 *   <li>每个请求都验签（X-TopUP-Key、X-TopUP-Timestamp、X-TopUP-Signature），时间戳和现在差超过 5 分钟拒收</li>
 *   <li>POST 必须带 Idempotency-Key：同一个 Key、同样的请求返回第一次的结果，请求不同返回 409；<b>24 小时后失效</b>（和 TopUP 一样，TG-1 的缺口）</li>
 *   <li>没开订单模式：{@code POST orders/} 先生成地址、再返回 403 order_mode_disabled（TopUP 现在的行为，TG-4）</li>
 *   <li>到账低于 1 USDT 不入账、不回调（TopUP {@code core.js} MIN_CREDIT）</li>
 *   <li>回调：{@code {id, type, created_at, data}}，金额是字符串；签名 = hex(HMAC-SHA256(Secret, 时间戳 \n 请求体))；交给 {@link #onCallback} 的接收方（测试直接发给 crm 的回调接口）</li>
 * </ul>
 * 测试可以：让它不通（{@link #down}）、变慢（{@link #delayMs}）、按顺序推动一笔提现的状态（{@link #moveWithdrawal}）、把回调扣下来以后再发或乱序发。
 * <p>
 * crm 在 Trading 版本上加的（技术方案 5.8、12.4，第 0 批）：
 * <ul>
 *   <li>开关 {@link #tg1}："TG-1 已上线"（商户单号永久唯一 → 409 duplicate_merchant_ref、能按商户单号查付款）/ 未上线（不查重、不能按单号查）</li>
 *   <li>409 request_in_progress：同一个商户单号正在处理（{@link #inProgressRefs}）</li>
 *   <li>开关 {@link #rejectedOccupiesRef}：被拒的请求（余额不足、超每天上限）占不占这个商户单号——两种都要测</li>
 *   <li>商户余额不足、超每天上限（{@link #dailyLimit}）、放款进人工审核（{@link #reviewThreshold}，状态 reviewing）</li>
 *   <li>回调：重复投递（{@link #redeliver}）、同事件号金额不同（{@link #sameEventOtherAmount}）、签名错（{@link #badSignature}）、
 *       时间戳偏差（{@link #signedAt}）、丢失（{@link #dropNextCallbacks}，丢掉的在 {@link #lost} 里，给补漏用）、入金冲正（{@link #reverseDeposit}）</li>
 *   <li>开关 {@link #tg2}："按时间段查到账"已上线 / 未上线（未上线只能按客户查，技术方案 5.8 方案 B）</li>
 * </ul>
 * 每天上限、审核中、request_in_progress 的错误码和状态名是【推断】（TopUP 那边 TG-1～TG-11 还没开工），等 TopUP 定了再对齐。
 */
public final class FakeTopUp implements AutoCloseable {

  /** 假 TopUP 发出的一个回调：请求头 + 原始请求体 */
  public record Callback(String eventId, String type, Map<String, String> headers, String body) {}

  /** 一笔提现（TopUP 的 withdrawals 表） */
  public static final class Withdrawal {
    public final String no;
    public final String chain;
    public final String to;
    public final BigDecimal amount;
    public final String customerId;
    public final String merchantRef;
    public volatile String status = "pending";
    public volatile String txid;
    public volatile String reason;
    /** 建单时刻（假 TopUP 自己的钟；第 7 批 B7-5 导出付款清单用） */
    public volatile Instant createdAt;

    Withdrawal(String no, String chain, String to, BigDecimal amount, String customerId, String merchantRef) {
      this.no = no;
      this.chain = chain;
      this.to = to;
      this.amount = amount;
      this.customerId = customerId;
      this.merchantRef = merchantRef;
    }
  }

  /** 一笔已入账的到账（TopUP 的 deposits 表，result = credited） */
  public record Deposit(long id, String customerId, String chain, String address, String txid, BigDecimal amount, BigDecimal fee, Instant time) {}

  private record Idem(String hash, int status, String response, Instant at) {}

  private static final ObjectMapper JSON = JsonMapper.builder().build();
  static final BigDecimal MIN_CREDIT = BigDecimal.ONE;

  public final String apiKey;
  public final String apiSecret;
  private final Clock wall;
  private HttpServer server;

  /** 打开时所有接口返回 503（"TopUP 不通"） */
  public volatile boolean down;
  /** 每个请求先等这么久再处理（模拟超时） */
  public volatile long delayMs;
  /**
   * crm-async-dispatch#1：非空时，发提现（POST withdrawals）进来先在这里等（最多 30 秒），用来模拟"TopUP 慢、发送还在路上"；
   * 每进来一个先放一个 {@link #withdrawEntered} 许可，用例按它知道发送线程已经发到这里
   */
  public volatile java.util.concurrent.CountDownLatch withdrawHold;
  public final java.util.concurrent.Semaphore withdrawEntered = new java.util.concurrent.Semaphore(0);
  /** 打开时提币请求处理完（已经建单、冻结）但回一个 503：模拟"TopUP 收下了、crm 没收到回应" */
  public volatile boolean loseWithdrawReply;
  /** crm 这个商户在 TopUP 的可用余额 */
  public volatile BigDecimal available = new BigDecimal("100000");
  /** TG-1 是否已上线（默认未上线，和 TopUP 现状一致） */
  public volatile boolean tg1;
  /** TG-2（按时间段查到账）是否已上线（默认未上线） */
  public volatile boolean tg2;
  /** 被拒的提现请求占不占商户单号 */
  public volatile boolean rejectedOccupiesRef;
  /** 每个 UTC 日提现总额上限；空 = 不限 */
  public volatile BigDecimal dailyLimit;
  /** 金额 ≥ 这个值的提现进人工审核（状态 reviewing）；空 = 都不审 */
  public volatile BigDecimal reviewThreshold;
  /** 正在处理的商户单号：再来同号请求回 409 request_in_progress */
  public final java.util.Set<String> inProgressRefs = ConcurrentHashMap.newKeySet();
  /** 被拒请求占用的商户单号（rejectedOccupiesRef 打开时） */
  private final java.util.Set<String> usedRefs = ConcurrentHashMap.newKeySet();
  private final Map<java.time.LocalDate, BigDecimal> daily = new ConcurrentHashMap<>();
  /** 接下来丢掉几个回调（不投递，放进 {@link #lost}） */
  public final AtomicInteger dropNextCallbacks = new AtomicInteger();
  /** 这些客户号查到账列表（GET deposits?customer_id=）回 503（B6-4 AC-13-03"某个客户查询失败"），别的客户照常 */
  public final java.util.Set<String> failDepositsFor = ConcurrentHashMap.newKeySet();
  public final List<Callback> lost = new CopyOnWriteArrayList<>();
  /** 回调交给谁；为空时攒在 {@link #pending} 里 */
  public volatile Consumer<Callback> onCallback;
  /** 收到一个请求、还没处理时先调一次（用例模拟"发出去之后、结果回来之前别的路径改了单子"）；用完自己清掉，{@link #reset} 也清 */
  public volatile Runnable onNextRequest;

  public final Map<String, Map<String, String>> customers = new ConcurrentHashMap<>();
  public final Map<String, Withdrawal> withdrawals = new ConcurrentHashMap<>();
  public final List<Deposit> deposits = new CopyOnWriteArrayList<>();
  public final List<Callback> pending = new CopyOnWriteArrayList<>();
  /** 收到的请求（方法 + 路径），测试核对"只提交了一次"等 */
  public final List<String> requests = new CopyOnWriteArrayList<>();
  /** 实际新建的提现笔数（防重键命中的不算） */
  public final AtomicInteger created = new AtomicInteger();
  private final Map<String, Idem> idem = new ConcurrentHashMap<>();

  /** crm-async-dispatch#2：把已有的防重记录（Idempotency-Key）都往前拨 {@code by}，模拟"过了这么久"（TopUP 24 小时后清掉，同上面 POST 的处理） */
  public void ageIdempotency(Duration by) {
    idem.replaceAll((k, v) -> new Idem(v.hash(), v.status(), v.response(), v.at().minus(by)));
  }
  /** 编号（提现单号、到账编号、事件 ID）在所有假 TopUP 之间都不重复：真的 TopUP 不会重号，测试库里会留着以前跑出来的数据 */
  private static final AtomicLong SEQ = new AtomicLong(System.currentTimeMillis() * 1000);
  private final AtomicLong seq = SEQ;

  public FakeTopUp(String apiKey, String apiSecret, Clock wall) {
    this.apiKey = apiKey;
    this.apiSecret = apiSecret;
    this.wall = wall;
  }

  public FakeTopUp(String apiKey, String apiSecret) {
    this(apiKey, apiSecret, Clock.systemUTC());
  }

  public FakeTopUp start() {
    try {
      server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    server.createContext("/", this::handle);
    server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(4));
    server.start();
    return this;
  }

  public String baseUrl() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  @Override
  public void close() {
    if (server != null) server.stop(0);
  }

  /** 清空状态（测试之间） */
  public void reset() {
    down = false;
    delayMs = 0;
    onNextRequest = null;
    java.util.concurrent.CountDownLatch h = withdrawHold;
    withdrawHold = null;
    if (h != null) h.countDown();
    withdrawEntered.drainPermits();
    loseWithdrawReply = false;
    available = new BigDecimal("100000");
    customers.clear();
    withdrawals.clear();
    deposits.clear();
    pending.clear();
    requests.clear();
    idem.clear();
    created.set(0);
    tg1 = false;
    tg2 = false;
    rejectedOccupiesRef = false;
    dailyLimit = null;
    reviewThreshold = null;
    inProgressRefs.clear();
    usedRefs.clear();
    daily.clear();
    dropNextCallbacks.set(0);
    lost.clear();
    failDepositsFor.clear();
  }

  // ---------- 地址 ----------

  /** 同一个客户同一条链永远是同一个地址；以太坊和 BSC 用同一个（合约地址同一套参数） */
  static String addressOf(String customerId, String chain) {
    // 以太坊、BSC：0x + 40 位十六进制；TRON：T 开头、34 位 Base58 字符（只有格式对，不是真的链上地址）
    String hex = TopUpSigner.signCallback("fake-topup-address", chain.equals("tron") ? "tron" : "evm", customerId);
    if (!chain.equals("tron")) return "0x" + hex.substring(0, 40);
    String alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz";
    StringBuilder sb = new StringBuilder("T");
    for (int i = 0; sb.length() < 34; i++) sb.append(alphabet.charAt((Integer.parseInt(hex.substring((i % 32) * 2, (i % 32) * 2 + 2), 16) + i) % alphabet.length()));
    return sb.toString();
  }

  /** 这个客户在这条链上已经生成的地址 */
  public Optional<String> address(String customerId, String chain) {
    return Optional.ofNullable(customers.getOrDefault(customerId, Map.of()).get(chain));
  }

  // ---------- 测试用：制造到账、推动提现 ----------

  /**
   * 链上向某个地址转了 amount USDT 并确认了。低于 1 USDT 的不入账、不回调（返回空）。
   * 地址不是任何客户的也不回调。
   */
  public Optional<Callback> deposit(String chain, String address, String amount) {
    String customer = null;
    for (var c : customers.entrySet()) {
      String a = c.getValue().get(chain);
      if (a != null && (chain.equals("tron") ? a.equals(address) : a.equalsIgnoreCase(address))) customer = c.getKey();
    }
    if (customer == null) return Optional.empty();
    BigDecimal amt = new BigDecimal(amount);
    if (amt.compareTo(MIN_CREDIT) < 0) return Optional.empty();
    String txid = (chain.equals("tron") ? "" : "0x") + TopUpSigner.signCallback("tx", String.valueOf(seq.incrementAndGet()), address);
    Deposit d = new Deposit(seq.incrementAndGet(), customer, chain, address, txid, amt, BigDecimal.ZERO, wall.instant());
    deposits.add(d);
    available = available.add(amt);
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("customer_id", d.customerId());
    data.put("chain", chain);
    data.put("address", address);
    data.put("txid", txid);
    data.put("amount", money(amt));
    data.put("fee", money(BigDecimal.ZERO));
    data.put("credited", money(amt));
    data.put("order_no", null);
    data.put("time", d.time().toString());
    return Optional.of(emit("deposit", data));
  }

  /**
   * 推动一笔提现：pending → approved（Amos 审核签名）→ broadcast → completed / failed；pending → rejected。
   * 返回这次状态变化的回调。
   */
  public Callback moveWithdrawal(String no, String status, String txid, String reason) {
    Withdrawal w = withdrawals.get(no);
    if (w == null) throw new IllegalArgumentException("没有这笔提现：" + no);
    w.status = status;
    if (txid != null) w.txid = txid;
    if (reason != null) w.reason = reason;
    if (status.equals("completed")) {
      // 冻结里扣掉
    } else if (status.equals("failed") || status.equals("rejected") || status.equals("cancelled")) {
      available = available.add(w.amount);
    }
    return emit("withdrawal.updated", withdrawalView(w));
  }

  /** 测试用：TopUP 那边直接有一笔付款（例如 crm 早先提交、返回丢了；或者同一个商户下别人建的），不发回调 */
  public Withdrawal addWithdrawal(String chain, String to, BigDecimal amount, String merchantRef) {
    String no = "WD-" + seq.incrementAndGet();
    Withdrawal w = new Withdrawal(no, chain, to, amount, null, merchantRef);
    w.createdAt = wall.instant();
    withdrawals.put(no, w);
    return w;
  }

  /**
   * 第 7 批 B7-5：TopUP 那边有一笔付款、crm 库里没有（恢复点之后 crm 发的付款，恢复后库里丢了）。带客户 id、状态、建单时刻，不发回调。
   */
  public Withdrawal addOrphanWithdrawal(String chain, String to, BigDecimal amount, String customerId, String merchantRef, String status, Instant at) {
    String no = "WD-" + seq.incrementAndGet();
    Withdrawal w = new Withdrawal(no, chain, to, amount, customerId, merchantRef);
    w.status = status;
    w.createdAt = at;
    withdrawals.put(no, w);
    return w;
  }

  /**
   * 第 7 批 B7-5（任务书 Q3 A）：TopUP 后台"导出付款清单"的格式（我方定）：CSV，表头
   * {@code withdrawal_no,merchant_ref,customer_id,chain,to_address,amount,status,created_at}，时间是带 Z 的 UTC。按建单时刻排。
   */
  public String exportWithdrawalsCsv() {
    StringBuilder b = new StringBuilder("withdrawal_no,merchant_ref,customer_id,chain,to_address,amount,status,created_at\n");
    withdrawals.values().stream().filter(w -> w.createdAt != null).sorted(java.util.Comparator.comparing((Withdrawal w) -> w.createdAt).thenComparing(w -> w.no))
        .forEach(w -> b.append(w.no).append(',').append(w.merchantRef == null ? "" : w.merchantRef).append(',')
            .append(w.customerId == null ? "" : w.customerId).append(',').append(w.chain).append(',').append(w.to).append(',')
            .append(money(w.amount)).append(',').append(w.status).append(',').append(w.createdAt).append('\n'));
    return b.toString();
  }

  /** 按商户单号（crm 的出金单号）找提现 */
  public Optional<Withdrawal> byMerchantRef(String ref) {
    return withdrawals.values().stream().filter(w -> ref.equals(w.merchantRef)).findFirst();
  }

  /** 生成一个签好名的回调，交给接收方或者攒起来 */
  public Callback emit(String type, Object data) {
    String id = "evt_" + TopUpSigner.signCallback("evt", String.valueOf(seq.incrementAndGet()), type).substring(0, 16);
    return emit(type, id, data);
  }

  /** 指定事件号发一个回调（到账回调的事件号由 TopUP 生成，和到账编号无关） */
  public Callback emit(String type, String id, Object data) {
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("id", id);
    payload.put("type", type);
    payload.put("created_at", wall.instant().toString());
    payload.put("data", data);
    String body = JSON.writeValueAsString(payload);
    Callback cb = signed(id, type, body, String.valueOf(wall.instant().getEpochSecond()));
    deliver(cb);
    return cb;
  }

  private void deliver(Callback cb) {
    if (dropNextCallbacks.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
      lost.add(cb);
      return;
    }
    Consumer<Callback> sink = onCallback;
    if (sink != null) sink.accept(cb);
    else pending.add(cb);
  }

  /** 同一个回调再投递一次（TopUP 重试：同一个事件号，新的时间戳和签名） */
  public Callback redeliver(Callback cb) {
    Callback again = resign(cb);
    deliver(again);
    return again;
  }

  /** 同一个事件号、但 data.amount 不同的回调（R-04-06 "待财务"），签好名投递 */
  @SuppressWarnings("unchecked")
  public Callback sameEventOtherAmount(Callback cb, String amount) {
    Map<String, Object> payload = JSON.readValue(cb.body(), LinkedHashMap.class);
    Map<String, Object> data = (Map<String, Object>) payload.get("data");
    data.put("amount", amount);
    data.put("credited", amount);
    Callback other = signed(cb.eventId(), cb.type(), JSON.writeValueAsString(payload), String.valueOf(wall.instant().getEpochSecond()));
    deliver(other);
    return other;
  }

  /**
   * 同一个事件号、data.time 改成给定的到账时刻（TopUP 迟到重发：到账是早先的事，回调现在才到），签名时间戳仍用当下；不投递，测试自己发
   *（crm-a-batch#2#8，#312 审查 🟡1）
   */
  @SuppressWarnings("unchecked")
  public Callback arrivedAt(Callback cb, Instant arrivedAt) {
    Map<String, Object> payload = JSON.readValue(cb.body(), LinkedHashMap.class);
    ((Map<String, Object>) payload.get("data")).put("time", arrivedAt.toString());
    return signed(cb.eventId(), cb.type(), JSON.writeValueAsString(payload), String.valueOf(wall.instant().getEpochSecond()));
  }

  /** 签名被改坏的回调（不投递，测试自己发） */
  public Callback badSignature(Callback cb) {
    Map<String, String> h = new LinkedHashMap<>(cb.headers());
    String sig = h.get("X-TopUP-Signature");
    h.put("X-TopUP-Signature", (sig.charAt(0) == '0' ? "1" : "0") + sig.substring(1));
    return new Callback(cb.eventId(), cb.type(), h, cb.body());
  }

  /** 用指定时间戳重新签名（测时间戳偏差 > 300 秒；不投递） */
  public Callback signedAt(Callback cb, long epochSeconds) {
    return signed(cb.eventId(), cb.type(), cb.body(), String.valueOf(epochSeconds));
  }

  /** 入金被冲正：发 deposit.reversed（技术方案 5.3，说明书 E-41；字段名【推断】） */
  public Callback reverseDeposit(Deposit d, String reason) {
    deposits.remove(d);
    available = available.subtract(d.amount());
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("deposit_id", String.valueOf(d.id()));
    data.put("customer_id", d.customerId());
    data.put("chain", d.chain());
    data.put("txid", d.txid());
    data.put("amount", money(d.amount()));
    data.put("time", wall.instant().toString());
    data.put("reason", reason);
    return emit("deposit.reversed", data);
  }

  /** 同一个回调重新签名（TopUP 重试时每次用新的时间戳） */
  public Callback resign(Callback cb) {
    return signed(cb.eventId(), cb.type(), cb.body(), String.valueOf(wall.instant().getEpochSecond()));
  }

  Callback signed(String id, String type, String body, String ts) {
    Map<String, String> h = new LinkedHashMap<>();
    h.put("Content-Type", "application/json");
    h.put("User-Agent", "TopUP-Callback/1");
    h.put("X-TopUP-Event-Id", id);
    h.put("X-TopUP-Timestamp", ts);
    h.put("X-TopUP-Signature", TopUpSigner.signCallback(apiSecret, ts, body));
    return new Callback(id, type, h, body);
  }

  static String money(BigDecimal v) {
    BigDecimal s = v.setScale(6, RoundingMode.DOWN).stripTrailingZeros();
    if (s.scale() < 2) s = s.setScale(2);
    return s.toPlainString();
  }

  static Map<String, Object> withdrawalView(Withdrawal w) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("withdrawal_no", w.no);
    m.put("kind", "payout");
    m.put("chain", w.chain);
    m.put("batch_no", null);
    m.put("customer_id", w.customerId);
    m.put("to", w.to);
    m.put("amount", money(w.amount));
    m.put("fee", money(BigDecimal.ZERO));
    m.put("status", w.status);
    m.put("txid", w.txid);
    m.put("reason", w.reason);
    m.put("merchant_ref", w.merchantRef);
    m.put("source", "api");
    m.put("created_at", Instant.now().toString());
    return m;
  }

  // ---------- HTTP ----------

  private void handle(HttpExchange ex) throws IOException {
    try {
      String raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      String pathAndQuery = ex.getRequestURI().getRawPath() + (ex.getRequestURI().getRawQuery() == null ? "" : "?" + ex.getRequestURI().getRawQuery());
      requests.add(ex.getRequestMethod() + " " + ex.getRequestURI().getRawPath());
      Runnable once = onNextRequest;
      if (once != null) {
        onNextRequest = null;
        once.run();
      }
      if (delayMs > 0) Thread.sleep(delayMs);
      if (down) {
        send(ex, 503, error("service_unavailable"));
        return;
      }
      String key = header(ex, "X-TopUP-Key");
      String ts = header(ex, "X-TopUP-Timestamp");
      String sig = header(ex, "X-TopUP-Signature");
      if (key.isEmpty() || ts.isEmpty() || sig.isEmpty() || !key.equals(apiKey)) {
        send(ex, 401, error("invalid_signature"));
        return;
      }
      if (!ts.matches("\\d{9,11}") || Math.abs(wall.instant().getEpochSecond() - Long.parseLong(ts)) > 300) {
        send(ex, 401, error("timestamp_expired"));
        return;
      }
      if (!TopUpSigner.same(TopUpSigner.signRequest(apiSecret, ts, ex.getRequestMethod(), pathAndQuery, raw), sig.toLowerCase())) {
        send(ex, 401, error("invalid_signature"));
        return;
      }
      String path = ex.getRequestURI().getRawPath().replaceFirst("^/api/v1/?", "").replaceAll("/+$", "");
      Map<String, String> q = query(ex.getRequestURI().getRawQuery());
      String route = ex.getRequestMethod() + " " + path;
      if (ex.getRequestMethod().equals("POST")) {
        String k = header(ex, "Idempotency-Key");
        if (!k.matches("[A-Za-z0-9_.:-]{8,128}")) {
          send(ex, 400, error("idempotency_key_required"));
          return;
        }
        String hash = TopUpSigner.signCallback("idem", pathAndQuery, raw);
        Idem prev = idem.get(k);
        // TopUP 的防重记录 24 小时后清掉（server/pay/daily.js）
        if (prev != null && Duration.between(prev.at(), wall.instant()).compareTo(Duration.ofHours(24)) > 0) {
          idem.remove(k);
          prev = null;
        }
        if (prev != null) {
          if (!prev.hash().equals(hash)) send(ex, 409, error("idempotency_conflict"));
          else send(ex, prev.status(), prev.response());
          return;
        }
        java.util.concurrent.CountDownLatch hold = withdrawHold;
        if (route.equals("POST withdrawals") && hold != null) {
          withdrawEntered.release();
          hold.await(30, java.util.concurrent.TimeUnit.SECONDS);
        }
        Reply r = post(route, JSON.readTree(raw.isEmpty() ? "{}" : raw));
        // 失败的请求不占用这个 Key（和 TopUP 一样），商户修正后可以用同一个 Key 重试
        if (r.status() == 200) idem.put(k, new Idem(hash, r.status(), r.body(), wall.instant()));
        if (route.equals("POST withdrawals") && loseWithdrawReply && r.status() == 200) {
          send(ex, 503, error("lost"));
          return;
        }
        send(ex, r.status(), r.body());
        return;
      }
      Reply r = get(route, q);
      send(ex, r.status(), r.body());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (RuntimeException e) {
      send(ex, 500, error("internal_error"));
    } finally {
      ex.close();
    }
  }

  record Reply(int status, String body) {}

  private Reply post(String route, JsonNode b) {
    switch (route) {
      case "POST customers" -> {
        String id = b.path("customer_id").asString("");
        if (!id.matches("[A-Za-z0-9_.@-]{1,128}")) return new Reply(422, error("invalid_param"));
        customers.computeIfAbsent(id, x -> new ConcurrentHashMap<>());
        return new Reply(200, customerView(id));
      }
      case "POST orders" -> {
        String id = b.path("customer_id").asString("");
        String chain = b.path("chain").asString("");
        if (!id.matches("[A-Za-z0-9_.@-]{1,128}")) return new Reply(422, error("invalid_param"));
        if (!chain.isEmpty() && !List.of("eth", "bsc", "tron").contains(chain)) return new Reply(422, error("invalid_param"));
        if (!chain.isEmpty()) customers.computeIfAbsent(id, x -> new ConcurrentHashMap<>()).computeIfAbsent(chain, c -> addressOf(id, c));
        // 商户没开订单模式：地址已经生成，建单返回 403
        return new Reply(403, error("order_mode_disabled"));
      }
      case "POST withdrawals" -> {
        if (!"payout".equals(b.path("kind").asString(""))) return new Reply(422, error("invalid_param"));
        String chain = b.path("chain").asString("tron");
        if (!List.of("eth", "bsc", "tron").contains(chain)) return new Reply(422, error("invalid_param"));
        String to = b.path("to").asString("");
        boolean okAddr = chain.equals("tron") ? to.matches("T[1-9A-HJ-NP-Za-km-z]{33}") : to.matches("0x[0-9a-fA-F]{40}");
        if (!okAddr) return new Reply(422, error("invalid_address"));
        BigDecimal amt;
        try {
          amt = new BigDecimal(b.path("amount").asString(""));
        } catch (NumberFormatException e) {
          return new Reply(422, error("invalid_param"));
        }
        if (amt.signum() <= 0 || amt.scale() > 6) return new Reply(422, error("invalid_param"));
        String ref = b.path("merchant_ref").asString("");
        if (!ref.isEmpty() && inProgressRefs.contains(ref)) return new Reply(409, error("request_in_progress"));
        // v1.1（TG-1）：商户单号永久唯一，用过的返回 409 duplicate_merchant_ref，带原来那笔的提现号（server/pay/core.js、common.js）
        if (tg1 && !ref.isEmpty()) {
          Optional<Withdrawal> used = byMerchantRef(ref);
          if (used.isPresent() || usedRefs.contains(ref)) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("code", "duplicate_merchant_ref");
            err.put("message", "merchant_ref already used by another withdrawal (see error.withdrawal_no)");
            err.put("field", "merchant_ref");
            err.put("withdrawal_no", used.map(w -> w.no).orElse(null));
            return new Reply(409, JSON.writeValueAsString(Map.of("error", err)));
          }
        }
        java.time.LocalDate today = java.time.LocalDate.ofInstant(wall.instant(), java.time.ZoneOffset.UTC);
        String reject = null;
        if (amt.compareTo(available) > 0) reject = "insufficient_balance";
        else if (dailyLimit != null && daily.getOrDefault(today, BigDecimal.ZERO).add(amt).compareTo(dailyLimit) > 0) reject = "daily_limit_exceeded";
        if (reject != null) {
          if (rejectedOccupiesRef && !ref.isEmpty()) usedRefs.add(ref);
          return new Reply(422, error(reject));
        }
        daily.merge(today, amt, BigDecimal::add);
        available = available.subtract(amt);
        String no = "WD-" + seq.incrementAndGet();
        Withdrawal w = new Withdrawal(no, chain, to, amt, b.path("customer_id").asString(null), b.path("merchant_ref").asString(null));
        w.createdAt = wall.instant();
        if (reviewThreshold != null && amt.compareTo(reviewThreshold) >= 0) w.status = "reviewing";
        withdrawals.put(no, w);
        created.incrementAndGet();
        emit("withdrawal.updated", withdrawalView(w));
        return new Reply(200, JSON.writeValueAsString(withdrawalView(w)));
      }
      default -> {
        return new Reply(404, error("not_found"));
      }
    }
  }

  private Reply get(String route, Map<String, String> q) {
    switch (route) {
      case "GET customers" -> {
        String id = q.getOrDefault("customer_id", "");
        if (!customers.containsKey(id)) return new Reply(404, error("not_found"));
        return new Reply(200, customerView(id));
      }
      case "GET balance" -> {
        return new Reply(200, JSON.writeValueAsString(Map.of("available", money(available), "frozen", money(BigDecimal.ZERO), "currency", "USDT")));
      }
      case "GET withdrawals" -> {
        String ref = q.getOrDefault("merchant_ref", "");
        if (!ref.isEmpty()) {
          // 按商户单号查是 TG-1 的一部分；没上线时当作参数不对
          if (!tg1) return new Reply(422, error("invalid_param"));
          return byMerchantRef(ref).map(w -> new Reply(200, JSON.writeValueAsString(withdrawalView(w)))).orElse(new Reply(404, error("not_found")));
        }
        Withdrawal w = withdrawals.get(q.getOrDefault("withdrawal_no", ""));
        if (w == null) return new Reply(404, error("not_found"));
        return new Reply(200, JSON.writeValueAsString(withdrawalView(w)));
      }
      case "GET deposits" -> {
        String id = q.getOrDefault("customer_id", "");
        // TG-2 没上线：只能按客户查（技术方案 5.8 方案 B）；上线后可以不带客户、按时间段 since / until（ISO 时刻）查
        if (id.isEmpty() && !tg2) return new Reply(422, error("invalid_param"));
        if (failDepositsFor.contains(id)) return new Reply(503, error("unavailable"));
        Instant since = q.containsKey("since") ? Instant.parse(q.get("since")) : Instant.MIN;
        Instant until = q.containsKey("until") ? Instant.parse(q.get("until")) : Instant.MAX;
        List<Map<String, Object>> items = new ArrayList<>();
        for (Deposit d : deposits.reversed()) {
          if (!id.isEmpty() && !id.equals(d.customerId())) continue;
          if (d.time().isBefore(since) || !d.time().isBefore(until)) continue;
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", String.valueOf(d.id()));
          m.put("customer_id", d.customerId());
          m.put("chain", d.chain());
          m.put("address", d.address());
          m.put("txid", d.txid());
          m.put("amount", money(d.amount()));
          m.put("fee", money(d.fee()));
          m.put("credited", money(d.amount().subtract(d.fee())));
          m.put("result", "credited");
          m.put("order_no", null);
          m.put("matched_by", null);
          m.put("time", d.time().toString());
          items.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("next_cursor", null);
        return new Reply(200, JSON.writeValueAsString(out));
      }
      default -> {
        return new Reply(404, error("not_found"));
      }
    }
  }

  private String customerView(String id) {
    List<Map<String, String>> addrs = new ArrayList<>();
    for (String c : List.of("eth", "bsc", "tron")) {
      String a = customers.getOrDefault(id, Map.of()).get(c);
      if (a != null) addrs.add(Map.of("chain", c, "address", a));
    }
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("customer_id", id);
    m.put("name", "");
    m.put("addresses", addrs);
    return JSON.writeValueAsString(m);
  }

  private static String error(String code) {
    return JSON.writeValueAsString(Map.of("error", Map.of("code", code, "message", code)));
  }

  private static String header(HttpExchange ex, String name) {
    String v = ex.getRequestHeaders().getFirst(name);
    return v == null ? "" : v;
  }

  private static Map<String, String> query(String raw) {
    Map<String, String> m = new LinkedHashMap<>();
    if (raw == null || raw.isEmpty()) return m;
    for (String kv : raw.split("&")) {
      int i = kv.indexOf('=');
      String k = URLDecoder.decode(i < 0 ? kv : kv.substring(0, i), StandardCharsets.UTF_8);
      String v = i < 0 ? "" : URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8);
      m.put(k, v);
    }
    return m;
  }

  private static void send(HttpExchange ex, int status, String body) throws IOException {
    byte[] b = body.getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().set("Content-Type", "application/json");
    ex.sendResponseHeaders(status, b.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(b);
    }
  }
}
