package app.crm.mt5sim;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 测试环境的 TopUP 模拟器（crm-demo-env#1，Amos 2026-12-25"没有 MT5 测试服，做一个模拟数据出来，让我将 crm 跑起来"）。
 * 和 MT5 模拟器、假邮箱放在同一个 mt5-sim 镜像里：<b>生产编排 compose.prod.yml 和生产镜像里都没有 mt5-sim</b>（crm update 的生产核对、
 * CI 的 prod-image 任务都查），crm-app 的 ProductionGuard 也拒绝生产的 TopUP 地址指向 mt5-sim。
 * <p>按 TopUP 开放 API 的签名和字段回应（和 crm-app 测试代码里的 FakeTopUp 同一套：每个请求验 X-TopUP-Key / Timestamp / Signature，
 * 时间戳差 5 分钟以上拒收；POST 必须带 Idempotency-Key）。只做 crm 主流程用得到的几个接口：
 * <ul>
 *   <li>POST customers、GET customers：确保客户、读客户视图（含地址）</li>
 *   <li>POST orders：生成这条链的地址，再回 403 order_mode_disabled（TopUP 现在的行为）</li>
 *   <li>GET deposits?customer_id=：某客户的到账（crm 补漏扫描用）</li>
 *   <li>POST withdrawals：付款单直接建成 pending，{@link #payoutDelayMs} 毫秒后变成 completed（带假 txid）并发回调——"打款总是成功"</li>
 *   <li>GET withdrawals?withdrawal_no=：查一笔付款</li>
 * </ul>
 * 地址按客户号算（同一客户同一条链永远同一个地址），所以模拟器重启（内存清空）后再给同一个客户转账，地址照样对得上。
 * <p>"假装客户转了一笔"：{@link #deposit} 记一笔到账、签好名发 {@code deposit} 回调给 crm-app（{@link #callbackUrl}）。
 * 入口是控制接口 {@code POST /sim/topup/deposit}（SimControlController）和服务器命令 {@code crm topup-sim deposit}。
 * <p>造意外情况（crm-topup-sim-faults#1，测试经理全面回归 X32 测不了的三项）：{@link #replay} 把某笔到账回调原样再发一次（同一个事件号；
 * 可换金额 = 同号不同额）；{@link #setPaused} 进入 / 退出"暂停服务"，暂停时开放 API 一律回 503 {@code service_unavailable}（和 TopUP 维护时一样；
 * crm-app 测试里的 FakeTopUp 也是这个错误码），下单（建客户、取地址、打款）和查状态（查客户、到账、付款）都不通；回调照发（到账、打款完成）。
 * 暂停状态和到账回调原文一起落盘，模拟器重启后还是暂停的，要显式退出。
 * <p>只在控制接口打开（dev、test profile）且端口不是 0 时启动；Key、签名密钥是测试服本机随机生成的（crm install / update 写进 .env 的
 * CRM_TOPUP_SIM_KEY / CRM_TOPUP_SIM_SECRET），没给就不启动。
 */
@Component
@ConditionalOnProperty(prefix = "mt5-sim", name = "control-enabled", havingValue = "true")
public class TopUpSim {
  private static final Logger log = LoggerFactory.getLogger(TopUpSim.class);
  private static final JsonMapper JSON = JsonMapper.builder().build();
  static final BigDecimal MIN_CREDIT = BigDecimal.ONE;
  static final List<String> CHAINS = List.of("eth", "bsc", "tron");

  /** 一笔付款（TopUP 的 withdrawals 表） */
  public static final class Payout {
    final String no;
    final String chain;
    final String to;
    final BigDecimal amount;
    final String customerId;
    final String merchantRef;
    final Instant createdAt;
    volatile String status = "pending";
    volatile String txid;

    Payout(String no, String chain, String to, BigDecimal amount, String customerId, String merchantRef, Instant createdAt) {
      this.no = no;
      this.chain = chain;
      this.to = to;
      this.amount = amount;
      this.customerId = customerId;
      this.merchantRef = merchantRef;
      this.createdAt = createdAt;
    }
  }

  /** 一笔到账 */
  public record Deposit(long id, String customerId, String chain, String address, String txid, BigDecimal amount, Instant time) {}

  /** 一次回调投递的结果：事件号、类型、crm-app 回的状态码（0 = 没发出去或没配回调地址）、回应正文（截到 300 字） */
  public record Delivery(String eventId, String type, int status, String response) {}

  record Idem(String hash, int status, String body) {}

  private record Reply(int status, String body) {}

  private final int port;
  private final String address;
  private final String apiKey;
  private final String apiSecret;
  private final String callbackUrl;
  private final long payoutDelayMs;
  private final Clock clock;
  private final AtomicLong seq = new AtomicLong(System.currentTimeMillis() * 1000);
  private final Map<String, Map<String, String>> customers = new ConcurrentHashMap<>();
  private final Map<String, Payout> payouts = new ConcurrentHashMap<>();
  private final List<Deposit> deposits = new CopyOnWriteArrayList<>();
  private final List<Delivery> deliveries = new CopyOnWriteArrayList<>();
  private final Map<String, Idem> idem = new ConcurrentHashMap<>();
  /** 发过的到账回调的 data（事件号 → data），{@link #replay} 用；只留最近 {@link #EVENTS_KEPT} 笔 */
  private final Map<String, Map<String, Object>> events = java.util.Collections.synchronizedMap(new LinkedHashMap<>());
  static final int EVENTS_KEPT = 1000;
  /** 暂停服务：开放 API 一律 503 service_unavailable（crm-topup-sim-faults#1） */
  private volatile boolean paused;
  private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
  private HttpServer server;

  public TopUpSim(@Value("${mt5-sim.topup-port:0}") int port, @Value("${server.address:127.0.0.1}") String address,
      @Value("${mt5-sim.topup-key:}") String apiKey, @Value("${mt5-sim.topup-secret:}") String apiSecret,
      @Value("${mt5-sim.topup-callback-url:}") String callbackUrl, @Value("${mt5-sim.topup-payout-delay-ms:3000}") long payoutDelayMs) {
    this.port = port;
    this.address = address;
    this.apiKey = apiKey == null ? "" : apiKey.strip();
    this.apiSecret = apiSecret == null ? "" : apiSecret.strip();
    this.callbackUrl = callbackUrl == null ? "" : callbackUrl.strip();
    this.payoutDelayMs = Math.max(0, payoutDelayMs);
    this.clock = Clock.systemUTC();
  }

  @PostConstruct
  void start() throws IOException {
    if (port == 0) return;
    if (apiKey.isEmpty() || apiSecret.isEmpty()) {
      log.warn("TopUP 模拟器没启动：没有 Key / 签名密钥（mt5-sim.topup-key / topup-secret，测试服由 crm install 生成）");
      return;
    }
    server = HttpServer.create(new InetSocketAddress(InetAddress.getByName(address), port < 0 ? 0 : port), 50);
    server.createContext("/", this::handle);
    server.setExecutor(pool);
    server.start();
    log.info("TopUP 模拟器在 {} 端口（回调发到 {}）", server.getAddress().getPort(), callbackUrl.isEmpty() ? "（没配，只记在内存）" : callbackUrl);
  }

  @PreDestroy
  void stop() {
    if (server != null) server.stop(0);
    pool.shutdownNow();
  }

  /** 实际监听的端口（没启动时 0） */
  public int port() {
    return server == null ? 0 : server.getAddress().getPort();
  }

  public boolean running() {
    return server != null;
  }

  /** 清空（/sim/reset） */
  public void reset() {
    customers.clear();
    payouts.clear();
    deposits.clear();
    deliveries.clear();
    idem.clear();
    events.clear();
    paused = false;
    mod.incrementAndGet();
  }

  public boolean paused() {
    return paused;
  }

  /** 进入 / 退出暂停服务；返回改之前是不是暂停的 */
  public boolean setPaused(boolean on) {
    boolean was = paused;
    paused = on;
    mod.incrementAndGet();
    log.info("TopUP 模拟器{}暂停服务", on ? "进入" : "退出");
    return was;
  }

  // ---- 落盘（crm-demo-env#5，SimStore）：测试服换版本重启后，取过的入金地址、到账、打款、回调记录、幂等记录都还在 ----
  record PayoutState(String no, String chain, String to, BigDecimal amount, String customerId, String merchantRef, Instant createdAt, String status, String txid) {}

  /** events、paused 是 crm-topup-sim-faults#1 加的：以前落的盘里没有（读出来是 null），按"没有可重放的、没暂停"恢复 */
  record State(long seq, Map<String, Map<String, String>> customers, List<PayoutState> payouts, List<Deposit> deposits, List<Delivery> deliveries,
      Map<String, Idem> idem, Map<String, Map<String, Object>> events, Boolean paused) {}

  private final AtomicLong mod = new AtomicLong();

  long mod() {
    return mod.get();
  }

  State snapshot() {
    List<PayoutState> ps = payouts.values().stream()
        .map(p -> new PayoutState(p.no, p.chain, p.to, p.amount, p.customerId, p.merchantRef, p.createdAt, p.status, p.txid)).toList();
    Map<String, Map<String, Object>> ev;
    synchronized (events) {
      ev = new LinkedHashMap<>(events);
    }
    return new State(seq.get(), new LinkedHashMap<>(customers), ps, new ArrayList<>(deposits), new ArrayList<>(deliveries), new LinkedHashMap<>(idem),
        ev, paused);
  }

  /** 恢复；还没完成的打款照常过一会儿完成、发回调（重启前没来得及发的补上） */
  void restore(State s) {
    if (s.customers() == null || s.payouts() == null || s.deposits() == null || s.deliveries() == null || s.idem() == null) {
      throw new IllegalStateException("TopUP 模拟器缺少 customers / payouts / deposits / deliveries / idem");
    }
    customers.clear();
    s.customers().forEach((k, v) -> customers.put(k, new ConcurrentHashMap<>(v)));
    payouts.clear();
    for (PayoutState x : s.payouts()) {
      Payout p = new Payout(x.no(), x.chain(), x.to(), x.amount(), x.customerId(), x.merchantRef(), x.createdAt());
      p.status = x.status();
      p.txid = x.txid();
      payouts.put(p.no, p);
    }
    deposits.clear();
    deposits.addAll(s.deposits());
    deliveries.clear();
    deliveries.addAll(s.deliveries());
    idem.clear();
    idem.putAll(s.idem());
    events.clear();
    if (s.events() != null) events.putAll(s.events());
    paused = Boolean.TRUE.equals(s.paused());
    seq.set(Math.max(seq.get(), s.seq()));
    for (Payout p : payouts.values()) if ("pending".equals(p.status)) pool.submit(() -> complete(p));
  }

  /** 现在的状态（控制接口 GET /sim/topup 用；不含 Key、密钥） */
  public Map<String, Object> state() {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("running", running());
    m.put("paused", paused);
    m.put("port", port());
    m.put("callbackUrl", callbackUrl);
    m.put("customers", customers.size());
    m.put("deposits", deposits.stream().map(d -> Map.of("id", d.id(), "customerId", d.customerId(), "chain", d.chain(), "amount", money(d.amount()),
        "txid", d.txid(), "time", d.time().toString())).toList());
    m.put("payouts", payouts.values().stream().sorted((a, b) -> a.createdAt.compareTo(b.createdAt)).map(TopUpSim::payoutView).toList());
    m.put("deliveries", List.copyOf(deliveries));
    return m;
  }

  /** crm 的链名（TRC20 / ERC20 / BSC）或 TopUP 的链名（tron / eth / bsc）→ TopUP 的链名；不认识 → null */
  static String providerChain(String chain) {
    String c = chain == null ? "" : chain.strip().toLowerCase(Locale.ROOT);
    return switch (c) {
      case "trc20", "tron" -> "tron";
      case "erc20", "eth" -> "eth";
      case "bsc" -> "bsc";
      default -> null;
    };
  }

  /** 同一个客户同一条链永远是同一个地址；以太坊和 BSC 用同一个（和 FakeTopUp 同一个算法） */
  static String addressOf(String customerId, String chain) {
    String hex = hmac("fake-topup-address", (chain.equals("tron") ? "tron" : "evm") + "\n" + customerId);
    if (!chain.equals("tron")) return "0x" + hex.substring(0, 40);
    String alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz";
    StringBuilder sb = new StringBuilder("T");
    for (int i = 0; sb.length() < 34; i++) sb.append(alphabet.charAt((Integer.parseInt(hex.substring((i % 32) * 2, (i % 32) * 2 + 2), 16) + i) % alphabet.length()));
    return sb.toString();
  }

  /** 已打款完成、并且 crm-app 收下了 withdrawal.updated 回调（回 2xx）的笔数（灌演示数据时等它） */
  public long payoutsAcknowledged() {
    return deliveries.stream().filter(d -> "withdrawal.updated".equals(d.type()) && d.status() / 100 == 2).count();
  }

  /**
   * 假装客户往自己的专属地址转了 amount USDT 并确认了：记一笔到账，签好名把 deposit 回调发给 crm-app，返回投递结果。
   * 客户号格式不对、这个客户还没在 TopUP 建档（没在门户入金页取过地址）、链不认识、金额不是正数 → IllegalArgumentException；
   * 低于 1 USDT 和真 TopUP 一样不入账、不回调。
   */
  public Delivery deposit(String customerId, String chain, String amount) {
    String id = customerId == null ? "" : customerId.strip();
    if (!id.matches("[A-Za-z0-9_.@-]{1,128}")) throw new IllegalArgumentException("客户号格式不对：" + customerId);
    String c = providerChain(chain);
    if (c == null) throw new IllegalArgumentException("链只认 TRC20、ERC20、BSC");
    BigDecimal amt;
    try {
      amt = new BigDecimal(amount == null ? "" : amount.strip());
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("金额不是数字：" + amount);
    }
    if (amt.signum() <= 0 || amt.scale() > 6) throw new IllegalArgumentException("金额要大于 0、最多 6 位小数");
    if (amt.compareTo(MIN_CREDIT) < 0) throw new IllegalArgumentException("低于 1 USDT 的到账 TopUP 不入账、不回调");
    Map<String, String> addrs = customers.get(id);
    if (addrs == null) throw new IllegalArgumentException("这个客户还没在门户的入金页取过地址（或客户号不对）：" + id);
    String addr = addrs.computeIfAbsent(c, k -> addressOf(id, k));
    String txid = (c.equals("tron") ? "" : "0x") + hmac("tx", seq.incrementAndGet() + "\n" + addr);
    Deposit d = new Deposit(seq.incrementAndGet(), id, c, addr, txid, amt, clock.instant());
    deposits.add(d);
    mod.incrementAndGet();
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("customer_id", id);
    data.put("chain", c);
    data.put("address", addr);
    data.put("txid", txid);
    data.put("amount", money(amt));
    data.put("fee", money(BigDecimal.ZERO));
    data.put("credited", money(amt));
    data.put("order_no", null);
    data.put("time", d.time().toString());
    String eventId = "evt_" + hmac("evt", seq.incrementAndGet() + "\ndeposit").substring(0, 16);
    remember(eventId, data);
    return send(eventId, "deposit", data);
  }

  private void remember(String id, Map<String, Object> data) {
    synchronized (events) {
      events.put(id, new LinkedHashMap<>(data));
      while (events.size() > EVENTS_KEPT) events.remove(events.keySet().iterator().next());
    }
  }

  /**
   * 把发过的某笔到账回调再发一次（crm-topup-sim-faults#1"回调重放"）：同一个事件号、同样的 data，重新签名（新的时间戳）。
   * amount 不为空时把 amount、credited 换成它（"同一事件号不同金额"）；不记新的到账。
   * 没有这个事件号（不是到账回调、记录早被挤掉、模拟器卷丢了）、金额不对 → IllegalArgumentException，不发。
   */
  public Delivery replay(String eventId, String amount) {
    String id = eventId == null ? "" : eventId.strip();
    Map<String, Object> data;
    synchronized (events) {
      data = events.get(id);
    }
    if (data == null) throw new IllegalArgumentException("没有这个到账回调（事件号不对，或不是到账回调）：" + eventId);
    Map<String, Object> copy = new LinkedHashMap<>(data);
    if (amount != null) {
      BigDecimal amt = amount(amount);
      copy.put("amount", money(amt));
      copy.put("credited", money(amt));
    }
    return send(id, "deposit", copy);
  }

  /** crm 库 deposit_address 里的一条入金地址：客户号、crm 的链名（TRC20 / ERC20 / BSC）、地址（crm-sim-restore-topup#1） */
  public record CrmAddress(String customerId, String chain, String address) {}

  /**
   * 核对 crm 库里的入金地址和模拟器的客户登记（crm-sim-restore-topup#1）：模拟器卷丢了（或测试服 compose.yml 没有 crm-mt5-sim 卷、每次换版本从空开始）
   * 以后，crm 库里还有地址，门户不会再找 TopUP 要地址，模拟器里就一直没有这个客户，{@code topup-sim deposit} 报"还没在门户的入金页取过地址"。
   * 回 {missing: 模拟器没登记的 [{customerId, chain, address}], mismatched: 对不上的 [{customerId, chain, address, expected, reason}], total}。
   * 对不上 = 客户号或链不认识、按 {@link #addressOf} 算出的地址和 crm 库里的不一样、模拟器里已登记的地址和 crm 库里的不一样。
   */
  public synchronized Map<String, Object> checkCustomers(List<CrmAddress> list) {
    List<Map<String, String>> missing = new ArrayList<>();
    List<Map<String, String>> mismatched = new ArrayList<>();
    for (CrmAddress a : list) {
      String bad = mismatch(a);
      if (bad != null) {
        Map<String, String> m = view(a);
        m.put("expected", expected(a));
        m.put("reason", bad);
        mismatched.add(m);
      } else if (customers.getOrDefault(a.customerId(), Map.of()).get(providerChain(a.chain())) == null) {
        missing.add(view(a));
      }
    }
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("missing", missing);
    m.put("mismatched", mismatched);
    m.put("total", list.size());
    return m;
  }

  /**
   * 按 crm 库里的入金地址补登记模拟器里没有的客户和链（crm-sim-restore-topup#1）。先整批核对：有一条对不上就一条都不补（绝不按模拟器的算法静默覆盖 crm 的地址），
   * 回 {added: [], skipped: [], mismatched: [...]}；都对得上才补，回 {added: 补上的 [{customerId, chain, address}], skipped: 已登记的条数, mismatched: []}。
   * 可以重复执行：已登记的不动。禁用的客户（登不进门户，没法重新取地址）一样补。
   */
  public synchronized Map<String, Object> restoreCustomers(List<CrmAddress> list) {
    Map<String, Object> check = checkCustomers(list);
    List<?> mismatched = (List<?>) check.get("mismatched");
    @SuppressWarnings("unchecked")
    List<Map<String, String>> missing = (List<Map<String, String>>) check.get("missing");
    Map<String, Object> m = new LinkedHashMap<>();
    if (!mismatched.isEmpty()) {
      m.put("added", List.of());
      m.put("skipped", 0);
      m.put("mismatched", mismatched);
      return m;
    }
    for (Map<String, String> a : missing) {
      customers.computeIfAbsent(a.get("customerId"), x -> new ConcurrentHashMap<>()).put(providerChain(a.get("chain")), a.get("address"));
    }
    if (!missing.isEmpty()) {
      mod.incrementAndGet();
      log.info("TopUP 模拟器按 crm 库补登记了 {} 条客户入金地址", missing.size());
    }
    m.put("added", missing);
    m.put("skipped", list.size() - missing.size());
    m.put("mismatched", List.of());
    return m;
  }

  /** 一条 crm 地址为什么对不上；对得上 → null */
  private String mismatch(CrmAddress a) {
    String id = a.customerId() == null ? "" : a.customerId();
    if (!id.matches("[A-Za-z0-9_.@-]{1,128}")) return "客户号格式不对";
    String c = providerChain(a.chain());
    if (c == null) return "链不认识（只认 TRC20、ERC20、BSC）";
    if (!addressOf(id, c).equals(a.address())) return "按模拟器的算法算出的地址和 crm 库里的不一样";
    String now = customers.getOrDefault(id, Map.of()).get(c);
    if (now != null && !now.equals(a.address())) return "模拟器里已登记的地址和 crm 库里的不一样";
    return null;
  }

  private String expected(CrmAddress a) {
    String id = a.customerId() == null ? "" : a.customerId();
    String c = providerChain(a.chain());
    if (c == null || !id.matches("[A-Za-z0-9_.@-]{1,128}")) return "";
    String now = customers.getOrDefault(id, Map.of()).get(c);
    return now != null && !now.equals(a.address()) ? now : addressOf(id, c);
  }

  private static Map<String, String> view(CrmAddress a) {
    Map<String, String> m = new LinkedHashMap<>();
    m.put("customerId", String.valueOf(a.customerId()));
    m.put("chain", String.valueOf(a.chain()));
    m.put("address", String.valueOf(a.address()));
    return m;
  }

  private static BigDecimal amount(String amount) {
    BigDecimal amt;
    try {
      amt = new BigDecimal(amount == null ? "" : amount.strip());
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("金额不是数字：" + amount);
    }
    if (amt.signum() <= 0 || amt.scale() > 6) throw new IllegalArgumentException("金额要大于 0、最多 6 位小数");
    return amt;
  }

  /** 生成并投递一个签好名的回调（同步：等 crm-app 回应） */
  Delivery send(String type, Object data) {
    return send("evt_" + hmac("evt", seq.incrementAndGet() + "\n" + type).substring(0, 16), type, data);
  }

  private Delivery send(String id, String type, Object data) {
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("id", id);
    payload.put("type", type);
    payload.put("created_at", clock.instant().toString());
    payload.put("data", data);
    String body = JSON.writeValueAsString(payload);
    String ts = String.valueOf(clock.instant().getEpochSecond());
    Delivery out;
    if (callbackUrl.isEmpty()) {
      out = new Delivery(id, type, 0, "没配回调地址（mt5-sim.topup-callback-url）");
    } else {
      try {
        HttpRequest req = HttpRequest.newBuilder(URI.create(callbackUrl)).timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/json").header("User-Agent", "TopUP-Callback/1")
            .header("X-TopUP-Event-Id", id).header("X-TopUP-Timestamp", ts).header("X-TopUP-Signature", hmac(apiSecret, ts + "\n" + body))
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        String text = res.body() == null ? "" : res.body();
        out = new Delivery(id, type, res.statusCode(), text.length() > 300 ? text.substring(0, 300) : text);
      } catch (IOException e) {
        out = new Delivery(id, type, 0, "发不出去：" + e.getClass().getSimpleName());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        out = new Delivery(id, type, 0, "被中断");
      }
    }
    deliveries.add(out);
    while (deliveries.size() > 200) deliveries.remove(0);
    mod.incrementAndGet();
    if (out.status() != 200) log.warn("TopUP 模拟器回调 {} {} 没成功：{} {}", type, id, out.status(), out.response());
    return out;
  }

  private void handle(HttpExchange ex) throws IOException {
    try {
      String raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      // 暂停服务（TopUP 维护）：验签之前就回 503，什么都不建、不查
      if (paused) {
        send(ex, 503, error("service_unavailable"));
        return;
      }
      String query = ex.getRequestURI().getRawQuery();
      String pathAndQuery = ex.getRequestURI().getRawPath() + (query == null ? "" : "?" + query);
      String key = header(ex, "X-TopUP-Key");
      String ts = header(ex, "X-TopUP-Timestamp");
      String sig = header(ex, "X-TopUP-Signature");
      if (key.isEmpty() || ts.isEmpty() || sig.isEmpty() || !same(key, apiKey)) {
        send(ex, 401, error("invalid_signature"));
        return;
      }
      if (!ts.matches("\\d{9,11}") || Math.abs(clock.instant().getEpochSecond() - Long.parseLong(ts)) > 300) {
        send(ex, 401, error("timestamp_expired"));
        return;
      }
      String expected = hmac(apiSecret, String.join("\n", ts, ex.getRequestMethod(), pathAndQuery, sha256(raw)));
      if (!same(expected, sig.toLowerCase(Locale.ROOT))) {
        send(ex, 401, error("invalid_signature"));
        return;
      }
      String path = ex.getRequestURI().getRawPath().replaceFirst("^/api/v1/?", "").replaceAll("/+$", "");
      String route = ex.getRequestMethod() + " " + path;
      if (ex.getRequestMethod().equals("POST")) {
        String k = header(ex, "Idempotency-Key");
        if (!k.matches("[A-Za-z0-9_.:-]{8,128}")) {
          send(ex, 400, error("idempotency_key_required"));
          return;
        }
        String hash = sha256(pathAndQuery + "\n" + raw);
        Idem prev = idem.get(k);
        if (prev != null) {
          if (!prev.hash().equals(hash)) send(ex, 409, error("idempotency_conflict"));
          else send(ex, prev.status(), prev.body());
          return;
        }
        Reply r = post(route, JSON.readTree(raw.isEmpty() ? "{}" : raw));
        if (r.status() == 200) {
          idem.put(k, new Idem(hash, r.status(), r.body()));
          mod.incrementAndGet();
        }
        send(ex, r.status(), r.body());
        return;
      }
      Reply r = get(route, query(query));
      send(ex, r.status(), r.body());
    } catch (RuntimeException e) {
      log.warn("TopUP 模拟器处理请求出错", e);
      send(ex, 500, error("internal_error"));
    } finally {
      ex.close();
    }
  }

  private Reply post(String route, JsonNode b) {
    switch (route) {
      case "POST customers" -> {
        String id = b.path("customer_id").asString("");
        if (!id.matches("[A-Za-z0-9_.@-]{1,128}")) return new Reply(422, error("invalid_param"));
        customers.computeIfAbsent(id, x -> new ConcurrentHashMap<>());
        mod.incrementAndGet();
        return new Reply(200, customerView(id));
      }
      case "POST orders" -> {
        String id = b.path("customer_id").asString("");
        String chain = b.path("chain").asString("");
        if (!id.matches("[A-Za-z0-9_.@-]{1,128}")) return new Reply(422, error("invalid_param"));
        if (!chain.isEmpty() && !CHAINS.contains(chain)) return new Reply(422, error("invalid_param"));
        if (!chain.isEmpty()) customers.computeIfAbsent(id, x -> new ConcurrentHashMap<>()).computeIfAbsent(chain, c -> addressOf(id, c));
        mod.incrementAndGet();
        return new Reply(403, error("order_mode_disabled"));
      }
      case "POST withdrawals" -> {
        if (!"payout".equals(b.path("kind").asString(""))) return new Reply(422, error("invalid_param"));
        String chain = b.path("chain").asString("tron");
        if (!CHAINS.contains(chain)) return new Reply(422, error("invalid_param"));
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
        Payout p = new Payout("WD-" + seq.incrementAndGet(), chain, to, amt, b.path("customer_id").asString(null), b.path("merchant_ref").asString(null), clock.instant());
        payouts.put(p.no, p);
        mod.incrementAndGet();
        // 打款总是成功：过一会儿变成 completed 并发回调（另起线程，不在 crm-app 这次请求里回调它自己）
        pool.submit(() -> complete(p));
        return new Reply(200, JSON.writeValueAsString(payoutView(p)));
      }
      default -> {
        return new Reply(404, error("not_found"));
      }
    }
  }

  private void complete(Payout p) {
    try {
      Thread.sleep(payoutDelayMs);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return;
    }
    p.txid = (p.chain.equals("tron") ? "" : "0x") + hmac("payout", p.no);
    p.status = "completed";
    mod.incrementAndGet();
    send("withdrawal.updated", payoutView(p));
  }

  private Reply get(String route, Map<String, String> q) {
    switch (route) {
      case "GET customers" -> {
        String id = q.getOrDefault("customer_id", "");
        if (!customers.containsKey(id)) return new Reply(404, error("not_found"));
        return new Reply(200, customerView(id));
      }
      case "GET balance" -> {
        return new Reply(200, JSON.writeValueAsString(Map.of("available", "100000.00", "frozen", "0.00", "currency", "USDT")));
      }
      case "GET withdrawals" -> {
        if (q.containsKey("merchant_ref")) return new Reply(422, error("invalid_param")); // TG-1 没上线：不能按商户单号查（和 TopUP 现状一致）
        Payout p = payouts.get(q.getOrDefault("withdrawal_no", ""));
        if (p == null) return new Reply(404, error("not_found"));
        return new Reply(200, JSON.writeValueAsString(payoutView(p)));
      }
      case "GET deposits" -> {
        String id = q.getOrDefault("customer_id", "");
        if (id.isEmpty()) return new Reply(422, error("invalid_param"));
        List<Map<String, Object>> items = new ArrayList<>();
        for (Deposit d : deposits.reversed()) {
          if (!id.equals(d.customerId())) continue;
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", String.valueOf(d.id()));
          m.put("customer_id", d.customerId());
          m.put("chain", d.chain());
          m.put("address", d.address());
          m.put("txid", d.txid());
          m.put("amount", money(d.amount()));
          m.put("fee", money(BigDecimal.ZERO));
          m.put("credited", money(d.amount()));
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

  static Map<String, Object> payoutView(Payout p) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("withdrawal_no", p.no);
    m.put("kind", "payout");
    m.put("chain", p.chain);
    m.put("batch_no", null);
    m.put("customer_id", p.customerId);
    m.put("to", p.to);
    m.put("amount", money(p.amount));
    m.put("fee", money(BigDecimal.ZERO));
    m.put("status", p.status);
    m.put("txid", p.txid);
    m.put("reason", null);
    m.put("merchant_ref", p.merchantRef);
    m.put("source", "api");
    m.put("created_at", p.createdAt.toString());
    return m;
  }

  private String customerView(String id) {
    List<Map<String, String>> addrs = new ArrayList<>();
    for (String c : CHAINS) {
      String a = customers.getOrDefault(id, Map.of()).get(c);
      if (a != null) addrs.add(Map.of("chain", c, "address", a));
    }
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("customer_id", id);
    m.put("name", "");
    m.put("addresses", addrs);
    return JSON.writeValueAsString(m);
  }

  static String money(BigDecimal v) {
    BigDecimal s = v.setScale(6, RoundingMode.DOWN).stripTrailingZeros();
    if (s.scale() < 2) s = s.setScale(2);
    return s.toPlainString();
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
      m.put(URLDecoder.decode(i < 0 ? kv : kv.substring(0, i), StandardCharsets.UTF_8), i < 0 ? "" : URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8));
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

  // 签名（和 TopUP、crm-app 的 TopUpSigner 一致）：请求 = hex(HMAC-SHA256(Secret, 时间戳 \n 方法 \n 路径和查询 \n hex(SHA-256(请求体))))；
  // 回调 = hex(HMAC-SHA256(Secret, 时间戳 \n 原始请求体))
  static String sha256(String s) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static String hmac(String secret, String data) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
      return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException | InvalidKeyException e) {
      throw new IllegalStateException(e);
    }
  }

  private static boolean same(String a, String b) {
    return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
  }
}
