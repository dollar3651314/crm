package app.crm.mt5sim;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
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
 * 演示数据（crm-demo-env#1，Amos 2026-12-25"没有 MT5 测试服，做一个模拟数据出来，让我将 crm 跑起来"）：只在测试环境（控制接口打开时才有这个类）。
 * <p>不直接写 crm 的库：用 crm-app 的真接口一步步做（和客户、员工在页面上点的一样），所以灌出来的数据和真走流程的一样，审计、通知、审批单也都有。
 * 在 crm-net 内网里直连 {@code http://crm-app:8080}（不经 Nginx；Cookie 自己记，测试服开了 HTTPS 时 Cookie 带 Secure 也照样带回去）。
 * <ul>
 *   <li>后台：服务器命令 {@code crm demo-seed} 先经 crm-app 的 {@code /internal/ops/demo-admin} 拿一张"演示管理员"（超管）的邀请令牌交给这里，
 *       这里设随机密码、绑 2FA、登录；</li>
 *   <li>客户：注册的邮箱验证码从本进程的假邮箱（{@link SmtpMock}）读；入金由本进程的 TopUP 模拟器（{@link TopUpSim}）发到账回调；
 *       MT5 账号由 crm 真开在本模拟器里，交易直接在模拟器里成交；</li>
 *   <li>按 crm 的限次走：发验证码每分钟最多 9 封（crm 按来源 IP 每分钟 10 封），同一个邮箱两次验证码隔 60 秒以上。</li>
 * </ul>
 * 生成的密码（演示客户共用一个、演示管理员一个）和管理员的 2FA 密钥只在结果里给一次（{@link #takeResult()} 读过就清掉），不写日志。
 * <p>接着灌（crm-demo-env#3，{@code crm demo-seed --resume}）：灌到一半断了，crm-app 先把演示管理员重置回"已邀请"（发新邀请），这里照常激活；
 * 已注册的客户不重注册，走门户"忘记密码"（发 reset 验证码 → 重设成这次的新密码 → 登录），再按门户、后台读到的真实状态只补没做完的步骤
 * （认证交了没有、审批过了没有、是不是 IB、开户入金划转交易做了没有、提现交了没有）。所以结束时每个演示账号的密码都是这次新生成的，照样只给一次。
 * <p>偶发故障（crm 回 503 LIMITER_UNAVAILABLE / BUSY：这两种都在改数据之前就拒了）退避重试几次（{@link #RETRY_PAUSES_MS}），还不行才算失败。
 */
@Component
@ConditionalOnProperty(prefix = "mt5-sim", name = "control-enabled", havingValue = "true")
public class DemoSeeder {
  private static final Logger log = LoggerFactory.getLogger(DemoSeeder.class);
  static final JsonMapper JSON = JsonMapper.builder().build();
  static final String DOMAIN = "demo.example.test";
  static final Pattern CODE = Pattern.compile("(?<!\\d)(\\d{6})(?!\\d)");
  /** 演示客户收款地址（TRC20 格式的假地址，打款由 TopUP 模拟器"假装"成功，不会真转账） */
  static final String PAYOUT_ADDRESS = "TLa2f6VPqDgRE67v1736s7bJ8Ray5wYjU7";

  /** 演示客户：邮箱前缀、姓名、国家、做到哪一步 */
  enum Kind { REGISTERED, KYC_PENDING, KYC_REJECTED, ACTIVE, IB_TOP, IB_SUB }

  record Person(String key, String name, String country, Kind kind) {}

  /** 24 个：4 个只注册、3 个认证待审、2 个认证被驳回、2 个 IB（一级、二级）、13 个正常交易的客户（其中 8 个挂在 IB 名下） */
  static final List<Person> PEOPLE = List.of(
      new Person("ib-somchai", "Somchai Prasert", "TH", Kind.IB_TOP),
      new Person("ib-nguyen", "Nguyen Van An", "VN", Kind.IB_SUB),
      new Person("anan", "Anan Wongsakul", "TH", Kind.ACTIVE),
      new Person("ploy", "Ploy Chaiyaporn", "TH", Kind.ACTIVE),
      new Person("minh", "Tran Minh Duc", "VN", Kind.ACTIVE),
      new Person("linh", "Pham Thi Linh", "VN", Kind.ACTIVE),
      new Person("budi", "Budi Santoso", "ID", Kind.ACTIVE),
      new Person("siti", "Siti Rahma", "ID", Kind.ACTIVE),
      new Person("ahmad", "Ahmad Faizal", "MY", Kind.ACTIVE),
      new Person("mei", "Tan Mei Ling", "MY", Kind.ACTIVE),
      new Person("wei", "Lim Wei Jie", "SG", Kind.ACTIVE),
      new Person("jose", "Jose Santos", "PH", Kind.ACTIVE),
      new Person("maria", "Maria Reyes", "PH", Kind.ACTIVE),
      new Person("kenji", "Kenji Sato", "JP", Kind.ACTIVE),
      new Person("arjun", "Arjun Mehta", "IN", Kind.ACTIVE),
      new Person("dara", "Dara Sok", "KH", Kind.KYC_PENDING),
      new Person("hana", "Hana Kim", "KR", Kind.KYC_PENDING),
      new Person("rizky", "Rizky Pratama", "ID", Kind.KYC_PENDING),
      new Person("thao", "Le Thu Thao", "VN", Kind.KYC_REJECTED),
      new Person("niran", "Niran Boonmee", "TH", Kind.KYC_REJECTED),
      new Person("farah", "Farah Aziz", "MY", Kind.REGISTERED),
      new Person("ken", "Ken Tanaka", "JP", Kind.REGISTERED),
      new Person("priya", "Priya Nair", "IN", Kind.REGISTERED),
      new Person("chen", "Chen Jia Hao", "SG", Kind.REGISTERED));

  /** 正常交易的客户里，挂在一级 IB 下的、挂在二级 IB 下的（按 PEOPLE 里的 key） */
  static final List<String> UNDER_TOP = List.of("anan", "ploy", "minh", "linh", "budi");
  static final List<String> UNDER_SUB = List.of("siti", "ahmad", "mei");
  /** 提现：两个审批通过后由 TopUP 模拟器打款完成，一个留着等审批 */
  static final List<String> WITHDRAW_PAID = List.of("anan", "wei");
  static final List<String> WITHDRAW_PENDING = List.of("jose");

  public enum State { IDLE, RUNNING, DONE, FAILED }

  /** 偶发故障重试前等多久（毫秒）：共试 1 + 这么多次（crm-demo-env#3）；用例改小 */
  static long[] RETRY_PAUSES_MS = {3_000, 10_000, 30_000};
  /** 这些错误码是 crm 在改数据之前就拒的偶发故障（限流服务 Redis 一时不可用、同时提交的人太多），重试安全 */
  static final java.util.Set<String> TRANSIENT_CODES = java.util.Set.of("LIMITER_UNAVAILABLE", "BUSY");

  private final Mt5Sim sim;
  private final TopUpSim topup;
  private final SmtpMock smtp;
  private final String crmUrl;
  private final long codeGapMs;
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private final SecureRandom random = new SecureRandom();

  private volatile State state = State.IDLE;
  private volatile String error;
  private volatile Instant startedAt;
  private volatile Instant finishedAt;
  private final List<String> steps = new CopyOnWriteArrayList<>();
  private Map<String, Object> result;
  private Map<String, Object> summary;

  public DemoSeeder(Mt5Sim sim, TopUpSim topup, SmtpMock smtp, @Value("${mt5-sim.demo-crm-url:http://crm-app:8080}") String crmUrl,
      @Value("${mt5-sim.demo-code-gap-ms:61000}") long codeGapMs) {
    this.sim = sim;
    this.topup = topup;
    this.smtp = smtp;
    this.crmUrl = crmUrl.endsWith("/") ? crmUrl.substring(0, crmUrl.length() - 1) : crmUrl;
    this.codeGapMs = codeGapMs;
  }

  /** 开始灌（后台线程）。已经在灌 → false；灌过或失败过、不是接着灌 → false */
  public synchronized boolean start(String inviteToken, String adminEmail) {
    return start(inviteToken, adminEmail, false);
  }

  /**
   * 开始灌；resume = 接着灌（crm-demo-env#3）：上一次失败了、灌完了、或者这个模拟器重启过（状态是 IDLE 但库里已有演示数据）都能接着灌，
   * 已有的跳过、没做完的补上。正在灌 → false。
   */
  public synchronized boolean start(String inviteToken, String adminEmail, boolean resume) {
    if (state == State.RUNNING || (state != State.IDLE && !resume)) return false;
    if (inviteToken == null || inviteToken.isBlank() || adminEmail == null || adminEmail.isBlank()) throw new IllegalArgumentException("要有演示管理员的邀请令牌和邮箱");
    if (!topup.running()) throw new IllegalStateException("TopUP 模拟器没启动（.env 里没有 CRM_TOPUP_SIM_KEY / CRM_TOPUP_SIM_SECRET？先 crm update）");
    state = State.RUNNING;
    startedAt = Instant.now();
    finishedAt = null;
    error = null;
    summary = null;
    result = null;
    steps.clear();
    Thread.ofVirtual().name("demo-seed").start(() -> {
      try {
        Map<String, Object> r = new Run(inviteToken.strip(), adminEmail.strip(), resume).run();
        synchronized (this) {
          result = r;
          state = State.DONE;
        }
        step("✓ 灌完了");
      } catch (Exception e) {
        log.warn("灌演示数据失败：{}", e.getMessage());
        error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        state = State.FAILED;
      } finally {
        finishedAt = Instant.now();
      }
    });
    return true;
  }

  /** 进度（不含密码） */
  public synchronized Map<String, Object> status() {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("state", state.name());
    m.put("startedAt", startedAt == null ? null : startedAt.toString());
    m.put("finishedAt", finishedAt == null ? null : finishedAt.toString());
    m.put("steps", List.copyOf(steps));
    m.put("error", error);
    m.put("summary", summary);
    m.put("resultReady", result != null);
    return m;
  }

  /** 结果（含生成的密码和 2FA 密钥）：只给一次，读过就清掉 */
  public synchronized Map<String, Object> takeResult() {
    Map<String, Object> r = result;
    result = null;
    return r;
  }

  private void step(String s) {
    steps.add(Instant.now().toString().substring(11, 19) + " " + s);
    log.info("灌演示数据：{}", s);
  }

  /** 一次灌数 */
  private final class Run {
    final String inviteToken;
    final String adminEmail;
    final boolean resume;
    final Session admin = new Session();
    final Map<String, Customer> customers = new LinkedHashMap<>();
    final Deque<Long> codeTimes = new ArrayDeque<>();
    final String customerPassword = password();
    final String adminPassword = password();
    String totpKey;
    long lastTotpStep = -1;
    String group;
    final List<String> symbolGroups = new ArrayList<>();
    long planId;
    /** 接着灌时跳过了几个已有的客户（只进进度） */
    int skipped;

    Run(String inviteToken, String adminEmail, boolean resume) {
      this.inviteToken = inviteToken;
      this.adminEmail = adminEmail;
      this.resume = resume;
    }

    Map<String, Object> run() throws Exception {
      adminLogin();
      rebatePlan();
      // 一级 IB、二级 IB 先建好，客户注册时带 IB 的推广码挂到名下
      Customer top = ensure(person("ib-somchai"), null);
      kyc(top);
      approveKyc(top);
      ibApply(top, null);
      Customer sub = ensure(person("ib-nguyen"), top.promoCode);
      kyc(sub);
      approveKyc(sub);
      ibApply(sub, top);
      for (Person p : PEOPLE) {
        if (customers.containsKey(p.key())) continue;
        String promo = UNDER_TOP.contains(p.key()) ? top.promoCode : UNDER_SUB.contains(p.key()) ? sub.promoCode : null;
        Customer c = ensure(p, promo);
        if (p.kind() == Kind.REGISTERED) continue;
        kyc(c);
        switch (p.kind()) {
          case KYC_PENDING -> { }
          case KYC_REJECTED -> rejectKyc(c);
          default -> {
            approveKyc(c);
            trade(c);
          }
        }
      }
      for (Customer ib : List.of(top, sub)) trade(ib);
      for (String k : WITHDRAW_PAID) withdraw(customers.get(k), true);
      for (String k : WITHDRAW_PENDING) withdraw(customers.get(k), false);
      waitPayouts();
      if (resume) step("接着灌：已有的客户 " + skipped + " 个没重注册（密码都重设成了这次的新密码），其余补齐");
      synchronized (DemoSeeder.this) {
        summary = summary();
      }
      Map<String, Object> r = new LinkedHashMap<>();
      r.put("adminEmail", adminEmail);
      r.put("adminPassword", adminPassword);
      r.put("adminTotpKey", totpKey);
      r.put("customerPassword", customerPassword);
      List<Map<String, Object>> list = new ArrayList<>();
      for (Customer c : customers.values()) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("email", c.email);
        m.put("name", c.person.name());
        m.put("customerNo", c.no);
        m.put("state", label(c));
        list.add(m);
      }
      r.put("customers", list);
      r.put("summary", summary());
      return r;
    }

    Map<String, Object> summary() {
      Map<String, Object> s = new LinkedHashMap<>();
      s.put("customers", customers.size());
      s.put("kycApproved", customers.values().stream().filter(c -> c.approved).count());
      s.put("kycPending", customers.values().stream().filter(c -> c.person.kind() == Kind.KYC_PENDING).count());
      s.put("kycRejected", customers.values().stream().filter(c -> c.person.kind() == Kind.KYC_REJECTED).count());
      s.put("mt5Accounts", customers.values().stream().filter(c -> c.login != 0).count());
      // 入金笔数、平仓笔数、出金按最后的真实状态数（接着灌时包括上一次做完的）
      s.put("deposits", customers.values().stream().filter(c -> c.deposited).count());
      s.put("trades", customers.values().stream().filter(c -> c.login != 0).mapToInt(c -> sim.closedTrades(c.login)).sum());
      s.put("withdrawalsPaid", customers.values().stream().filter(c -> "DONE".equals(c.withdrawal)).count());
      s.put("withdrawalsPending", customers.values().stream().filter(c -> "PENDING".equals(c.withdrawal)).count());
      s.put("ibs", customers.values().stream().filter(c -> c.ibNo != null).count());
      return s;
    }

    String label(Customer c) {
      return switch (c.person.kind()) {
        case REGISTERED -> "只注册（还没交认证）";
        case KYC_PENDING -> "认证待审";
        case KYC_REJECTED -> "认证被驳回";
        case IB_TOP -> "一级 IB（推广码 " + c.promoCode + "）";
        case IB_SUB -> "二级 IB（推广码 " + c.promoCode + "）";
        case ACTIVE -> "已认证、有 MT5 账号和入金" + (WITHDRAW_PAID.contains(c.person.key()) ? "、出金已打款"
            : WITHDRAW_PENDING.contains(c.person.key()) ? "、出金待审批" : "");
      };
    }

    // ---------- 后台 ----------

    void adminLogin() throws Exception {
      step("演示管理员：设密码、绑 2FA、登录后台");
      JsonNode set = admin.post("/api/admin/auth/invite/password", Map.of("token", inviteToken, "password", adminPassword)).ok("设演示管理员密码");
      totpKey = set.path("manualKey").asString("");
      if (totpKey.isEmpty()) throw new IllegalStateException("设演示管理员密码后没拿到 2FA 密钥");
      admin.post("/api/admin/auth/invite/confirm", Map.of("token", inviteToken, "code", totp())).ok("绑 2FA");
      JsonNode login = admin.post("/api/admin/auth/login", Map.of("email", adminEmail, "password", adminPassword)).ok("后台登录");
      admin.post("/api/admin/auth/totp", Map.of("ticket", login.path("ticket").asString(""), "code", totp())).ok("后台 2FA（后台 IP 白名单开着时，先 crm admin-ip remove 或在测试服上不开白名单）");
    }

    /** 当前 30 秒一步的码；同一步的码用过一次就等下一步（crm 不收重复的码） */
    String totp() throws Exception {
      long stepNo = System.currentTimeMillis() / 30_000;
      while (stepNo <= lastTotpStep) {
        Thread.sleep(500);
        stepNo = System.currentTimeMillis() / 30_000;
      }
      lastTotpStep = stepNo;
      return totpAt(totpKey, stepNo);
    }

    void rebatePlan() throws Exception {
      step("同步 MT5 组和品种，建演示返佣方案");
      JsonNode opts = null;
      for (int i = 0; i < 30; i++) {
        if (i % 5 == 0) admin.post("/api/admin/mt/sync", Map.of()).ok("同步 MT5 组和品种");
        Thread.sleep(1000);
        opts = admin.get("/api/admin/rebate/options").ok("读返佣方案选项");
        if (opts.path("groups").size() > 0 && opts.path("symbolGroups").size() > 0) break;
      }
      if (opts == null || opts.path("groups").size() == 0 || opts.path("symbolGroups").size() == 0) throw new IllegalStateException("30 秒内没同步到 MT5 组和品种");
      for (JsonNode g : opts.path("groups")) {
        String name = g.isString() ? g.asString() : g.path("name").asString(g.path("group").asString(""));
        if (group == null || name.toLowerCase(Locale.ROOT).contains("standard")) group = name;
      }
      for (JsonNode s : opts.path("symbolGroups")) symbolGroups.add(s.isString() ? s.asString() : s.path("name").asString(s.path("symbolGroup").asString("")));
      if (resume && existingPlan()) return;
      List<Map<String, Object>> cells = cells();
      JsonNode plan = admin.post("/api/admin/rebate/plans", Map.of("name", PLAN_NAME, "cells", cells)).ok("建返佣方案");
      planId = plan.path("id").asLong();
      admin.post("/api/admin/rebate/plans/" + planId + "/submit", Map.of("cells", cells, "reason", "演示数据", "chains", List.of())).ok("提交返佣方案");
      approveFirst("RB_PLAN", null);
    }

    static final String PLAN_NAME = "演示返佣方案";

    /** 接着灌：上一次建过演示返佣方案就用它（生效了直接用；还在审批就批掉；还是草稿就提交再批）。没有 → false，照常新建 */
    boolean existingPlan() throws Exception {
      for (JsonNode p : admin.get("/api/admin/rebate/plans?size=50").ok("读返佣方案列表").path("items")) {
        if (!PLAN_NAME.equals(p.path("name").asString(""))) continue;
        planId = p.path("id").asLong();
        JsonNode open = p.path("open");
        if (!open.isMissingNode() && !open.isNull() && "DRAFT".equals(open.path("status").asString(""))) {
          admin.post("/api/admin/rebate/plans/" + planId + "/submit", Map.of("cells", cells(), "reason", "演示数据", "chains", List.of())).ok("提交返佣方案");
          approveFirst("RB_PLAN", null);
        } else if (!open.isMissingNode() && !open.isNull() && "PENDING".equals(open.path("status").asString(""))) {
          approveFirst("RB_PLAN", null);
        }
        step("接着灌：演示返佣方案已有，接着用");
        return true;
      }
      return false;
    }

    List<Map<String, Object>> cells() {
      List<Map<String, Object>> cells = new ArrayList<>();
      for (String sg : symbolGroups) {
        Map<String, Object> cell = new LinkedHashMap<>();
        cell.put("group", group);
        cell.put("symbolGroup", sg);
        cell.put("symbol", null);
        cell.put("cap", sg.toLowerCase(Locale.ROOT).startsWith("metal") ? 8 : 10);
        cells.add(cell);
      }
      return cells;
    }

    /** 领取并通过一张待审批单（类型 + 摘要里带的客户号，摘要不看时传 null） */
    void approveFirst(String type, Customer c) throws Exception {
      long id = pending(type, c);
      admin.post("/api/admin/approvals/" + id + "/claim", Map.of()).ok("领取审批单");
      admin.post("/api/admin/approvals/" + id + "/approve", Map.of("note", "演示数据")).ok("审批通过");
    }

    long pending(String type, Customer c) throws Exception {
      for (int i = 0; i < 20; i++) {
        long id = pendingNow(type, c);
        if (id > 0) return id;
        Thread.sleep(500);
      }
      throw new IllegalStateException("没找到待审批的 " + type + (c == null ? "" : "（" + c.no + "）"));
    }

    /** 现在有没有这张待审批单（没有回 0）。领取了还没审完的（CLAIMED，接着灌时上一次断在领取和审批之间）也算：同一个演示管理员可以再领 */
    long pendingNow(String type, Customer c) throws Exception {
      JsonNode rows = admin.get("/api/admin/approvals?tab=all").ok("读审批列表").path("rows");
      for (JsonNode r : rows) {
        String st = r.path("status").asString("");
        if (!("PENDING".equals(st) || "CLAIMED".equals(st)) || !type.equals(r.path("type").asString(""))) continue;
        // 认证单的摘要带客户号，提现单的摘要带姓名
        if (c != null && !r.toString().contains(c.no) && !r.toString().contains(c.person.name())) continue;
        return r.path("id").asLong();
      }
      return 0;
    }

    void ibApply(Customer c, Customer parent) throws Exception {
      if (c.isIb || (resume && pendingNow("IB_APPLY", c) > 0)) {
        // 接着灌：已经是 IB（或申请交了还没批）→ 不重复申请，批掉、读推广码
        if (!c.isIb) approveFirst("IB_APPLY", c);
        readIb(c);
        return;
      }
      step("申请 IB：" + c.person.name() + (parent == null ? "（一级）" : "（二级，上级 " + parent.person.name() + "）"));
      long customerId = customerId(c);
      Map<String, Object> body = new LinkedHashMap<>();
      body.put("customerId", customerId);
      body.put("parent", parent == null ? null : parent.ibNo);
      body.put("planId", parent == null ? planId : null);
      List<Map<String, Object>> rows = new ArrayList<>();
      for (String sg : symbolGroups) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("group", group);
        row.put("symbolGroup", sg);
        row.put("symbol", "");
        row.put("values", parent == null ? List.of("5.00") : List.of("5.00", "2.00"));
        rows.add(row);
      }
      body.put("rows", rows);
      body.put("reason", "演示数据");
      body.put("requestId", UUID.randomUUID().toString());
      admin.post("/api/admin/ib/apply", body).ok("申请 IB");
      approveFirst("IB_APPLY", null);
      readIb(c);
    }

    void readIb(Customer c) throws Exception {
      c.isIb = true;
      c.ibNo = c.no;
      JsonNode ib = admin.get("/api/admin/ib/" + c.ibNo).ok("读 IB");
      c.promoCode = ib.path("promoCode").asString("");
      if (c.promoCode.isEmpty()) throw new IllegalStateException("IB 没有推广码");
    }

    long customerId(Customer c) throws Exception {
      JsonNode items = admin.get("/api/admin/customers?size=10&q=" + enc(c.no)).ok("按客户号查客户").path("items");
      for (JsonNode i : items) if (c.no.equals(i.path("customerNo").asString(i.path("no").asString("")))) return i.path("id").asLong();
      if (items.size() == 1) return items.get(0).path("id").asLong();
      throw new IllegalStateException("后台查不到客户 " + c.no);
    }

    // ---------- 客户 ----------

    Person person(String key) {
      return PEOPLE.stream().filter(p -> p.key().equals(key)).findFirst().orElseThrow();
    }

    /** 有就接着用（接着灌：重设密码、登录、读状态），没有就注册 */
    Customer ensure(Person p, String promo) throws Exception {
      if (resume) {
        Customer c = existing(p);
        if (c != null) return c;
      }
      return register(p, promo);
    }

    /**
     * 接着灌：后台按邮箱查这个演示客户；有 → 门户"忘记密码"重设成这次的新密码（原密码谁也没见过）、登录、读真实状态（认证、IB、账号、提现），
     * 没有 → null（照常注册）。
     */
    Customer existing(Person p) throws Exception {
      Customer c = new Customer(p, p.key() + "@" + DOMAIN);
      String no = null;
      // 后台客户列表按客户号或姓名前缀搜、邮箱打码（前 2 位 + ***）：按姓名搜，姓名相同且打码邮箱对得上的才算
      for (JsonNode i : admin.get("/api/admin/customers?size=10&q=" + enc(p.name())).ok("按姓名查客户").path("items")) {
        if (p.name().equals(i.path("name").asString("")) && maskedEmail(c.email).equalsIgnoreCase(i.path("email").asString(""))) {
          no = i.path("customerNo").asString("");
        }
      }
      if (no == null || no.isEmpty()) return null;
      step("接着灌：已有客户 " + p.name() + "，重设密码、补没做完的");
      String code = emailCode(c, "reset", null);
      c.s.post("/api/portal/auth/reset-password", Map.of("email", c.email, "code", code, "password", customerPassword)).ok("重设客户密码");
      c.s.post("/api/portal/auth/login", Map.of("email", c.email, "password", customerPassword)).ok("客户登录");
      JsonNode me = c.s.get("/api/portal/auth/me").ok("读客户信息");
      c.no = me.path("customerNo").asString(no);
      c.isIb = me.path("isIb").asBoolean(false);
      c.kycStatus = c.s.get("/api/portal/kyc").ok("读认证状态").path("status").asString("NONE");
      c.approved = "APPROVED".equals(c.kycStatus);
      for (JsonNode a : c.s.get("/api/portal/accounts").ok("读 MT5 账号").path("accounts")) {
        if (c.login == 0 && a.path("login").asLong() != 0) {
          c.login = a.path("login").asLong();
          c.accountBalance = a.path("balance").asDouble(0);
        }
      }
      BigDecimal main = me.path("mainBalance").isMissingNode() || me.path("mainBalance").isNull() ? BigDecimal.ZERO : new BigDecimal(me.path("mainBalance").asString("0"));
      c.deposited = main.signum() > 0 || c.accountBalance > 0;
      for (JsonNode w : c.s.get("/api/portal/withdrawals").ok("读提现记录").path("items")) {
        String st = w.path("status").asString("");
        if (!"WITHDRAWN".equals(st) && !"REJECTED".equals(st) && !"FAILED".equals(st) && !"REFUNDED".equals(st)) c.withdrawal = st;
      }
      customers.put(p.key(), c);
      skipped++;
      return c;
    }

    Customer register(Person p, String promo) throws Exception {
      Customer c = new Customer(p, p.key() + "@" + DOMAIN);
      step("注册客户：" + p.name() + "（" + c.email + "）");
      String code = emailCode(c, "register", p.country());
      Map<String, Object> body = new LinkedHashMap<>();
      body.put("email", c.email);
      body.put("code", code);
      body.put("password", customerPassword);
      body.put("country", p.country());
      body.put("name", p.name());
      body.put("lang", "zh");
      if (promo != null) body.put("promoCode", promo);
      JsonNode r = c.s.post("/api/portal/auth/register", body).ok("注册");
      c.no = r.path("customerNo").asString("");
      if (c.no.isEmpty()) throw new IllegalStateException("注册后没拿到客户号");
      c.kycStatus = "NONE";
      customers.put(p.key(), c);
      return c;
    }

    /** 发验证码并从假邮箱读出来：按 crm 的限次排队（每分钟最多 9 封；同一个邮箱隔 61 秒） */
    String emailCode(Customer c, String purpose, String country) throws Exception {
      long now = System.currentTimeMillis();
      while (!codeTimes.isEmpty() && now - codeTimes.peekFirst() > 60_000) codeTimes.pollFirst();
      if (codeTimes.size() >= 9) Thread.sleep(60_000 - (now - codeTimes.peekFirst()) + 500);
      if (c.lastCodeAt > 0) {
        long wait = c.lastCodeAt + codeGapMs - System.currentTimeMillis();
        if (wait > 0) Thread.sleep(wait);
      }
      int before = smtp.list(c.email).size();
      Map<String, Object> body = new LinkedHashMap<>();
      body.put("email", c.email);
      body.put("purpose", purpose);
      if (country != null) body.put("country", country);
      c.s.post("/api/portal/auth/code", body).ok("发邮箱验证码");
      c.lastCodeAt = System.currentTimeMillis();
      codeTimes.addLast(c.lastCodeAt);
      for (int i = 0; i < 60; i++) {
        List<SmtpMock.Mail> mails = smtp.list(c.email);
        for (int j = mails.size() - 1; j >= before; j--) {
          Matcher m = CODE.matcher(mails.get(j).text());
          if (m.find()) return m.group(1);
        }
        Thread.sleep(500);
      }
      throw new IllegalStateException("30 秒内假邮箱没收到 " + c.email + " 的验证码");
    }

    void kyc(Customer c) throws Exception {
      if (!"NONE".equals(c.kycStatus) && !"REVOKED".equals(c.kycStatus)) return; // 接着灌：交过了
      step("交认证：" + c.person.name());
      Map<String, String> fields = new LinkedHashMap<>();
      fields.put("docType", "ID_CARD");
      fields.put("docNo", "DEMO" + c.no);
      fields.put("expiry", "2034-12-31");
      fields.put("birthDate", "1990-0" + (1 + Math.floorMod(c.no.hashCode(), 9)) + "-15");
      fields.put("country", c.person.country());
      fields.put("nationality", c.person.country());
      fields.put("fullName", c.person.name());
      fields.put("address", "88 Demo Road, Demo City");
      fields.put("phone", "+6681" + String.format("%07d", Math.floorMod(c.no.hashCode(), 10_000_000)));
      fields.put("terms", "v1");
      fields.put("risk", "v1");
      Map<String, byte[]> files = new LinkedHashMap<>();
      int[][] colors = {{40, 90, 160}, {60, 120, 90}, {170, 120, 60}, {120, 70, 140}};
      int i = 0;
      for (String f : List.of("front", "back", "selfie", "addressProof")) files.put(f, png(400, 250, colors[i++]));
      c.s.multipart("/api/portal/kyc", fields, files).ok("交认证");
      c.kycStatus = "SUBMITTED";
    }

    void approveKyc(Customer c) throws Exception {
      if (c.approved) return; // 接着灌：批过了
      step("认证通过：" + c.person.name());
      approveFirst("KYC", c);
      c.approved = true;
      c.kycStatus = "APPROVED";
    }

    void rejectKyc(Customer c) throws Exception {
      if ("REJECTED".equals(c.kycStatus)) return; // 接着灌：驳回过了
      step("认证驳回：" + c.person.name());
      long id = pending("KYC", c);
      admin.post("/api/admin/approvals/" + id + "/claim", Map.of()).ok("领取审批单");
      admin.post("/api/admin/kyc/approvals/" + id + "/reject",
          Map.of("items", List.of(Map.of("item", "SELFIE", "reasonCode", "UNREADABLE", "reasonText", "自拍看不清，请重拍")), "reason", "演示数据：自拍看不清"))
          .ok("驳回认证");
      c.kycStatus = "REJECTED";
    }

    /** 开 MT5 账号、入金（TopUP 模拟器发到账回调）、钱包划到 MT5、在模拟器里做几笔交易 */
    void trade(Customer c) throws Exception {
      if (c.login != 0 && c.deposited && c.accountBalance > 0 && (!sim.hasLogin(c.login) || sim.closedTrades(c.login) > 0)) {
        // 接着灌：开户、入金、划转、交易都做过了（模拟器重启过、账号不在模拟器里的，交易记录补不回来，不影响登录演示）
        if (!sim.hasLogin(c.login)) step("接着灌：" + c.person.name() + " 的 MT5 账号不在这个模拟器里（模拟器重启过），跳过交易");
        return;
      }
      step("开户、入金、划转、交易：" + c.person.name());
      int lev = List.of(100, 200, 500).get(Math.floorMod(c.person.key().hashCode(), 3));
      if (c.login == 0) {
        JsonNode acc = c.s.post("/api/portal/accounts", Map.of("type", "STANDARD", "leverage", lev)).ok("开 MT5 账号");
        c.login = acc.path("login").asLong();
        if (c.login == 0) throw new IllegalStateException("开户没拿到 MT5 登录号（回应里没有 login）"); // 不拼回应原文：报错进日志和灌数进度（#214 审查 🟡C）
      }
      int amount = 1000 + 500 * Math.floorMod(c.person.key().hashCode(), 19);
      if (!c.deposited) {
        c.s.get("/api/portal/deposit/address?chain=TRC20").ok("取入金地址");
        TopUpSim.Delivery d = topup.deposit(c.no, "TRC20", amount + ".00");
        if (d.status() != 200) throw new IllegalStateException("入金回调 crm-app 回 " + d.status() + "（" + errorCode(d.response()) + "）");
        waitFor(() -> mainBalance(c).compareTo(BigDecimal.valueOf(amount)) >= 0, "入金到账");
        c.deposited = true;
      }
      if (!sim.hasLogin(c.login)) {
        step("接着灌：" + c.person.name() + " 的 MT5 账号不在这个模拟器里（模拟器重启过），跳过划转和交易");
        return;
      }
      int toMt5 = amount * 3 / 5;
      if (c.accountBalance <= 0) {
        c.s.post("/api/portal/transfers/wallet-to-mt5", Map.of("login", c.login, "amount", toMt5 + ".00", "requestId", UUID.randomUUID().toString())).ok("钱包划到 MT5");
        waitFor(() -> sim.balanceOf(c.login) >= toMt5 - 0.001, "划转到 MT5");
        c.accountBalance = toMt5;
      }
      String[][] plan = {{"EURUSD", "buy", "0.30", "1.08500", "1.08720"}, {"XAUUSD", "sell", "0.05", "2350.00", "2341.50"}, {"EURUSD", "sell", "0.20", "1.08800", "1.08910"}};
      for (String[] t : plan) {
        if (!sim.hasSymbol(t[0])) continue;
        Map<String, Object> open = sim.open(c.login, t[0], t[1], Double.parseDouble(t[2]), Double.parseDouble(t[3]));
        long pos = ((Number) open.get("PositionID")).longValue();
        sim.close(pos, null, Double.parseDouble(t[4]));
      }
      if (sim.hasSymbol("EURUSD")) sim.open(c.login, "EURUSD", "buy", 0.10, 1.08600);
    }

    BigDecimal mainBalance(Customer c) throws Exception {
      JsonNode me = c.s.get("/api/portal/auth/me").ok("读客户信息");
      JsonNode b = me.path("mainBalance");
      return b.isMissingNode() || b.isNull() ? BigDecimal.ZERO : new BigDecimal(b.asString("0"));
    }

    void withdraw(Customer c, boolean pay) throws Exception {
      if (c.withdrawal == null) {
        step("提现：" + c.person.name() + (pay ? "（审批通过、模拟器打款）" : "（留着等审批）"));
        String code = emailCode(c, "withdraw", null);
        c.s.post("/api/portal/withdrawals", Map.of("chain", "TRC20", "address", PAYOUT_ADDRESS, "amount", "200.00", "code", code, "requestId",
            UUID.randomUUID().toString())).ok("提交提现");
        c.withdrawal = "PENDING";
      }
      // 接着灌：交了还没批的批掉；已经在付款或付完了的不动
      if (pay && "PENDING".equals(c.withdrawal)) {
        approveFirst("WITHDRAW", c);
        c.withdrawal = "PAYING";
      }
    }

    /** 等要打款的提现都到"已完成"（按门户里每笔提现的真实状态，不按模拟器内存里的计数：接着灌时模拟器可能重启过） */
    void waitPayouts() throws Exception {
      step("等模拟器打款完成");
      for (String k : WITHDRAW_PAID) {
        Customer c = customers.get(k);
        waitFor(() -> {
          for (JsonNode w : c.s.get("/api/portal/withdrawals").ok("读提现记录").path("items")) {
            if ("DONE".equals(w.path("status").asString(""))) {
              c.withdrawal = "DONE";
              return true;
            }
          }
          return false;
        }, "模拟器打款");
      }
    }
  }

  /** 一个登录会话（Cookie 自己记：Secure 的 Cookie 经内网 http 也照样带回去） */
  final class Session {
    final Map<String, String> cookies = new LinkedHashMap<>();

    Resp get(String path) throws Exception {
      return send(HttpRequest.newBuilder(URI.create(crmUrl + path)).GET());
    }

    Resp post(String path, Object body) throws Exception {
      return send(HttpRequest.newBuilder(URI.create(crmUrl + path)).header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))));
    }

    Resp multipart(String path, Map<String, String> fields, Map<String, byte[]> files) throws Exception {
      String bd = "----demo" + UUID.randomUUID().toString().replace("-", "");
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      for (var f : fields.entrySet()) {
        out.write(("--" + bd + "\r\nContent-Disposition: form-data; name=\"" + f.getKey() + "\"\r\n\r\n" + f.getValue() + "\r\n").getBytes(StandardCharsets.UTF_8));
      }
      for (var f : files.entrySet()) {
        out.write(("--" + bd + "\r\nContent-Disposition: form-data; name=\"" + f.getKey() + "\"; filename=\"" + f.getKey() + ".png\"\r\nContent-Type: image/png\r\n\r\n")
            .getBytes(StandardCharsets.UTF_8));
        out.write(f.getValue());
        out.write("\r\n".getBytes(StandardCharsets.UTF_8));
      }
      out.write(("--" + bd + "--\r\n").getBytes(StandardCharsets.UTF_8));
      return send(HttpRequest.newBuilder(URI.create(crmUrl + path)).header("Content-Type", "multipart/form-data; boundary=" + bd)
          .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray())));
    }

    /**
     * 发请求；crm 回偶发故障（503 LIMITER_UNAVAILABLE / BUSY，都在改数据之前就拒了）按 {@link #RETRY_PAUSES_MS} 退避重试（crm-demo-env#3：
     * 测试服上一次 Redis 调用出错就让第 12 个客户注册失败、整批中断）。别的错误不重试，照常报出来。
     */
    private Resp send(HttpRequest.Builder b) throws Exception {
      HttpRequest req = b.timeout(Duration.ofSeconds(30)).build();
      Resp r = sendOnce(req);
      for (int i = 0; i < RETRY_PAUSES_MS.length && transientFailure(r); i++) {
        String what = req.method() + " " + req.uri().getPath();
        log.warn("灌演示数据：{} 回 {} {}，{} 秒后重试（第 {} 次）", what, r.status(), errorCode(r.body()), RETRY_PAUSES_MS[i] / 1000.0, i + 1);
        step("crm 一时忙（" + errorCode(r.body()) + "），" + RETRY_PAUSES_MS[i] / 1000 + " 秒后重试：" + what);
        Thread.sleep(RETRY_PAUSES_MS[i]);
        r = sendOnce(req);
      }
      return r;
    }

    private Resp sendOnce(HttpRequest req0) throws Exception {
      // 原请求不带 Cookie（get / post / multipart 都不设），每次按当前记下的 Cookie 现加：重试带的是上一次回应新设的
      HttpRequest.Builder b = HttpRequest.newBuilder(req0, (n, v) -> true);
      if (!cookies.isEmpty()) {
        StringBuilder sb = new StringBuilder();
        cookies.forEach((k, v) -> sb.append(sb.isEmpty() ? "" : "; ").append(k).append('=').append(v));
        b.header("Cookie", sb.toString());
      }
      HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
      for (String sc : r.headers().allValues("set-cookie")) {
        String pair = sc.split(";", 2)[0];
        int eq = pair.indexOf('=');
        if (eq <= 0) continue;
        String name = pair.substring(0, eq).strip();
        String value = pair.substring(eq + 1).strip();
        if (value.isEmpty() || sc.toLowerCase(Locale.ROOT).contains("max-age=0")) cookies.remove(name);
        else cookies.put(name, value);
      }
      return new Resp(r.statusCode(), r.body());
    }
  }

  record Resp(int status, String body) {
    /** 2xx 就回 JSON，否则按 crm 的错误码报出来（不带请求内容） */
    JsonNode ok(String what) {
      JsonNode n;
      try {
        n = body == null || body.isBlank() ? JSON.createObjectNode() : JSON.readTree(body);
      } catch (RuntimeException e) {
        n = JSON.createObjectNode();
      }
      if (status / 100 != 2) {
        throw new IllegalStateException(what + "失败：HTTP " + status + " " + n.path("code").asString("") + " " + n.path("message").asString(""));
      }
      return n;
    }
  }

  final class Customer {
    final Person person;
    final String email;
    final Session s;
    String no;
    String ibNo;
    String promoCode;
    long login;
    long lastCodeAt;
    boolean approved;
    /** 认证状态（NONE / SUBMITTED / APPROVED / REJECTED / REVOKED，门户 /api/portal/kyc 的口径） */
    String kycStatus = "NONE";
    boolean isIb;
    boolean deposited;
    double accountBalance;
    /** 进行中的提现状态（门户口径：PENDING 待审批、PAYING 付款中、DONE 已完成）；没有 = null */
    String withdrawal;

    Customer(Person person, String email) {
      this.person = person;
      this.email = email;
      this.s = new Session();
    }
  }

  // ---------- 小工具 ----------

  interface Check {
    boolean ok() throws Exception;
  }

  static void waitFor(Check c, String what) throws Exception {
    for (int i = 0; i < 120; i++) {
      if (c.ok()) return;
      Thread.sleep(500);
    }
    throw new IllegalStateException(what + "：60 秒内没有完成");
  }

  /** 偶发故障：503 且错误码是 {@link #TRANSIENT_CODES} 里的 */
  static boolean transientFailure(Resp r) {
    return r.status() == 503 && TRANSIENT_CODES.contains(errorCode(r.body()));
  }

  /** crm 回应里的错误码（取不到就写"无错误码"）；报错只带它，不带回应原文 */
  static String errorCode(String body) {
    try {
      String code = body == null || body.isBlank() ? "" : JSON.readTree(body).path("code").asString("");
      return code.matches("[A-Z0-9_]{1,64}") ? code : "无错误码";
    } catch (RuntimeException e) {
      return "无错误码";
    }
  }

  /** 和 crm 后台客户列表一样打码：邮箱 @ 前留 2 位（不到 3 位留 1 位）+ *** */
  static String maskedEmail(String email) {
    int at = email.indexOf('@');
    String name = email.substring(0, at);
    return (name.length() <= 2 ? name.substring(0, 1) : name.substring(0, 2)) + "***" + email.substring(at);
  }

  static String enc(String s) {
    return URLEncoder.encode(s, StandardCharsets.UTF_8);
  }

  /** 随机密码：大小写字母、数字、符号都有，20 位 */
  String password() {
    String up = "ABCDEFGHJKLMNPQRSTUVWXYZ", low = "abcdefghijkmnpqrstuvwxyz", dig = "23456789", sym = "-_!@#";
    String all = up + low + dig;
    StringBuilder sb = new StringBuilder();
    sb.append(up.charAt(random.nextInt(up.length()))).append(low.charAt(random.nextInt(low.length()))).append(dig.charAt(random.nextInt(dig.length())))
        .append(sym.charAt(random.nextInt(sym.length())));
    while (sb.length() < 20) sb.append(all.charAt(random.nextInt(all.length())));
    return sb.toString();
  }

  /** RFC 6238（SHA-1、6 位、30 秒），密钥是 Base32 */
  static String totpAt(String base32, long step) throws Exception {
    Mac mac = Mac.getInstance("HmacSHA1");
    mac.init(new SecretKeySpec(base32(base32), "HmacSHA1"));
    byte[] h = mac.doFinal(ByteBuffer.allocate(8).putLong(step).array());
    int o = h[h.length - 1] & 15;
    int v = ((h[o] & 0x7f) << 24) | ((h[o + 1] & 0xff) << 16) | ((h[o + 2] & 0xff) << 8) | (h[o + 3] & 0xff);
    return String.format("%06d", v % 1_000_000);
  }

  static byte[] base32(String s) {
    String a = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    int buf = 0, bits = 0;
    for (char ch : s.toUpperCase(Locale.ROOT).replace("=", "").replace(" ", "").toCharArray()) {
      int v = a.indexOf(ch);
      if (v < 0) throw new IllegalArgumentException("2FA 密钥不是 Base32");
      buf = (buf << 5) | v;
      bits += 5;
      if (bits >= 8) {
        out.write((buf >> (bits - 8)) & 0xff);
        bits -= 8;
      }
    }
    return out.toByteArray();
  }

  /** 一张纯色 PNG（证件图的占位：演示数据不放真人证件） */
  static byte[] png(int w, int h, int[] rgb) {
    try {
      ByteArrayOutputStream raw = new ByteArrayOutputStream();
      for (int y = 0; y < h; y++) {
        raw.write(0);
        for (int x = 0; x < w; x++) {
          raw.write(rgb[0]);
          raw.write(rgb[1]);
          raw.write(rgb[2]);
        }
      }
      Deflater d = new Deflater();
      d.setInput(raw.toByteArray());
      d.finish();
      ByteArrayOutputStream z = new ByteArrayOutputStream();
      byte[] buf = new byte[8192];
      while (!d.finished()) z.write(buf, 0, d.deflate(buf));
      d.end();
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      out.write(new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'});
      chunk(out, "IHDR", ByteBuffer.allocate(13).putInt(w).putInt(h).put((byte) 8).put((byte) 2).put((byte) 0).put((byte) 0).put((byte) 0).array());
      chunk(out, "IDAT", z.toByteArray());
      chunk(out, "IEND", new byte[0]);
      return out.toByteArray();
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void chunk(ByteArrayOutputStream out, String type, byte[] data) throws java.io.IOException {
    byte[] t = type.getBytes(StandardCharsets.US_ASCII);
    out.write(ByteBuffer.allocate(4).putInt(data.length).array());
    out.write(t);
    out.write(data);
    CRC32 crc = new CRC32();
    crc.update(t);
    crc.update(data);
    out.write(ByteBuffer.allocate(4).putInt((int) crc.getValue()).array());
  }
}
