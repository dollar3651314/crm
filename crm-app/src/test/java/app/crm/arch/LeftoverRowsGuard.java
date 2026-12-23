package app.crm.arch;

import app.crm.funds.api.FundTxStatus;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * 机器检查：测试类跑完，业务表 customer、staff、fund_tx 里不能留下本类造的行（问题索引"往共用表插数据的用例没删干净"第 4 次，
 * #131 复审代码走查发现新用例往这三张表插了没删；C165 ③ 升机器检查，主会话 2026-12-22 定方案 A）。
 *
 * <p>和 {@link SharedRowsGuard} 的分工：那个对字典 / 配置表取整行快照、逐列比；这三张是业务表，几乎每个业务用例都建客户、资金单，
 * 整表快照又慢又全红。这里只按 id 区间数"本类新增的行"：类开始前记下每张表（customer、staff、fund_tx，crm-leftover-rows#2 起加 review_scope）的 {@code MAX(id)}，类结束后数 {@code id > 开始值} 的行
 * （surefire 单进程、按类先后跑，pom 没开并行，所以这一段新增的行就是这个类造的；Spring 上下文里的定时任务在测试 profile 下大多关着，
 * 开着的会把它造的行算到当时在跑的类头上）。
 *
 * <p>两档：
 * <ul>
 *   <li><b>硬规则</b>：留下<b>进行中</b>的资金单（{@link #ACTIVE}：待发 / 处理中 / 付款中 / 待付款 / 付款状态不明 / 状态不明 / 待人工）——
 *       别的类的全局任务会捡走它（例如 {@code WithdrawalRepo#waitPaymentIds} 选全库的待付款出金），跑的先后不同就时红时绿。没有名单。</li>
 *   <li><b>存量名单</b>：留下客户、员工、终态资金单——和 {@link LeftoverRowsBaseline} 比，名单外的类留行就红，名单里的类超过登记的行数也红；
 *       名单只许变短。</li>
 * </ul>
 *
 * <p>第 1 步只报告（{@link #REPORT_ONLY}）量出存量后，第 2 步冻结了 {@link LeftoverRowsBaseline}、打开判定。每个留行的类照样写一行进
 * {@code target/surefire-reports/leftover-rows.tsv}（backend job 整个目录作为产物上传），方便看名单能不能再变短。
 * 名单里某一项这次一行都没留也算问题（"名单条目不再命中"），逼着删掉。用例自己清理用 {@link TestRows}。
 *
 * <p>直接用 JDBC 连测试库（同 {@link SharedRowsGuard#connect}）；连不上库、表还没建时这个类不核。
 */
public class LeftoverRowsGuard implements BeforeAllCallback, AfterAllCallback {
  /** 只报告、不让测试类红。第 1 步（量存量）是 true；第 2 步冻结名单后是 false（PR #145） */
  static final boolean REPORT_ONLY = false;

  /** 要核的业务表（都有自增主键 id） */
  /**
   * 核的表。{@code review_scope}（返佣在审登记，只改状态不删）是 #130 ② 留下的：不进 SharedRowsGuard 的整表快照（业务单据），
   * 9 个返佣用例类留行没人管，crm-leftover-rows#2 起按同样的 id 区间数、进存量名单（只许变短）
   */
  static final List<String> TABLES = List.of("customer", "staff", "fund_tx", "review_scope");

  /** 进行中的资金单：留下就会被别的类的全局任务捡走（硬规则） */
  static final Set<FundTxStatus> ACTIVE = EnumSet.of(FundTxStatus.PENDING, FundTxStatus.PROCESSING, FundTxStatus.PAYING, FundTxStatus.WAIT_PAYMENT,
      FundTxStatus.PAYOUT_UNKNOWN, FundTxStatus.UNKNOWN, FundTxStatus.MANUAL,
      // 第 7 批 B7-2：恢复数据后停住、等确认后由 B7-3 / B7-4 接着处理的（合 staging 时新加的状态）
      FundTxStatus.PENDING_FIN_CONFIRM, FundTxStatus.APPROVED_WAITING);

  /** 终态的资金单：不会再被任务捡走，留下只算"插了没删"（进存量名单） */
  static final Set<FundTxStatus> TERMINAL = EnumSet.of(FundTxStatus.RECEIVED, FundTxStatus.DONE, FundTxStatus.FAILED, FundTxStatus.FAILED_VOID,
      FundTxStatus.REFUNDED, FundTxStatus.REJECTED, FundTxStatus.WITHDRAWN, FundTxStatus.PARTIAL, FundTxStatus.PARTIAL_DEBT_REPAID,
      // 第 7 批 B7-4：调账执行失败·可用不足（FundTxServiceImpl 里没有从它出去的转移）
      FundTxStatus.EXEC_FAILED);

  /** 存量名单里"进行中资金单最多留几张"的键（和表名放在同一张小表里） */
  static final String ACTIVE_KEY = "fund_tx_active";

  /** 报告文件（相对 crm-app，surefire 的工作目录） */
  static final Path REPORT = Path.of("target", "surefire-reports", "leftover-rows.tsv");

  private static final ExtensionContext.Namespace NS = ExtensionContext.Namespace.create(LeftoverRowsGuard.class);

  /** 类开始前每张表（TABLES）的 MAX(id)（空表为 0） */
  public record Marks(Map<String, Long> maxIds) {}

  /**
   * 一个类留下的行。
   *
   * @param counts 每张表新增几行（表名 → 行数，TABLES 里每张都有，没有为 0）
   * @param activeFundTx 进行中的资金单（"id 类型 状态"），按 id
   * @param unknownStatus 状态既不在 {@link #ACTIVE} 也不在 {@link #TERMINAL} 的资金单（"id 类型 状态"）：新加了状态没分档，按进行中处理
   */
  public record Leftover(Map<String, Integer> counts, List<String> activeFundTx, List<String> unknownStatus) {
    boolean empty() {
      return counts.values().stream().allMatch(n -> n == 0);
    }
  }

  @Override
  public void beforeAll(ExtensionContext context) {
    try (Connection c = SharedRowsGuard.connect()) {
      context.getStore(NS).put("marks", marks(c));
    } catch (SQLException e) {
      Marks zero = beforeMigration(e);
      if (zero != null) context.getStore(NS).put("marks", zero);
      // 其余连不上库的：这个类不核（同 SharedRowsGuard）
    }
  }

  @Override
  public void afterAll(ExtensionContext context) throws IOException {
    Marks before = context.getStore(NS).get("marks", Marks.class);
    if (before == null) return;
    Leftover left;
    try (Connection c = SharedRowsGuard.connect()) {
      left = leftover(c, before);
    } catch (SQLException e) {
      return;
    }
    String cls = context.getRequiredTestClass().getName();
    if (!left.empty()) report(cls, left);
    List<String> problems = problems(cls, left, LeftoverRowsBaseline.ROWS);
    if (!REPORT_ONLY && !problems.isEmpty()) {
      throw new AssertionError("测试类 " + context.getRequiredTestClass().getSimpleName() + " 跑完，业务表里留下了本类造的行（别的类的全局任务、按整表数的断言"
          + "会按跑的先后时红时绿）：\n  " + String.join("\n  ", problems)
          + "\n在 @AfterEach / @AfterAll 里删掉自己造的客户、员工、资金单（arch/LeftoverRowsGuard）");
    }
  }

  /** MySQL：账号对这个库没有任何权限（运行账号的权限是迁移跑完由 RuntimeGrants 给的，第一个类开始时还没有） */
  static final int DB_ACCESS_DENIED = 1044;

  /**
   * 第一个类开始时库还没迁移：运行账号连库就报 1044。这时这些表都还没有，开始值按 0 记，照样核——
   * 以前直接不核，排第一的类造的行就漏了（PR #145 第 2 步 PerfEventsDbTest 两次排第一量成 0，换了顺序就红）。别的错返回 null（不核）
   */
  static Marks beforeMigration(SQLException e) {
    if (e.getErrorCode() != DB_ACCESS_DENIED) return null;
    Map<String, Long> m = new LinkedHashMap<>();
    for (String t : TABLES) m.put(t, 0L);
    return new Marks(m);
  }

  /** 记下每张表（TABLES）现在的 MAX(id)（库还没迁移时见 {@link #beforeMigration}） */
  static Marks marks(Connection c) throws SQLException {
    Map<String, Long> m = new LinkedHashMap<>();
    try (Statement st = c.createStatement()) {
      for (String t : TABLES) {
        try (ResultSet rs = st.executeQuery("SELECT COALESCE(MAX(id), 0) FROM " + t)) {
          rs.next();
          m.put(t, rs.getLong(1));
        }
      }
    }
    return new Marks(m);
  }

  /** 数 id 大于开始值的行；资金单另外列出进行中的、没分档的 */
  static Leftover leftover(Connection c, Marks before) throws SQLException {
    Map<String, Integer> counts = new LinkedHashMap<>();
    for (String t : TABLES) {
      try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM " + t + " WHERE id > ?")) {
        ps.setLong(1, before.maxIds().get(t));
        try (ResultSet rs = ps.executeQuery()) {
          rs.next();
          counts.put(t, rs.getInt(1));
        }
      }
    }
    List<String> active = new ArrayList<>();
    List<String> unknown = new ArrayList<>();
    try (PreparedStatement ps = c.prepareStatement("SELECT id, type, status FROM fund_tx WHERE id > ? ORDER BY id")) {
      ps.setLong(1, before.maxIds().get("fund_tx"));
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String row = rs.getLong(1) + " " + rs.getString(2) + " " + rs.getString(3);
          switch (classify(rs.getString(3))) {
            case ACTIVE -> active.add(row);
            case UNKNOWN -> unknown.add(row);
            case TERMINAL -> { }
          }
        }
      }
    }
    return new Leftover(counts, active, unknown);
  }

  enum Kind { ACTIVE, TERMINAL, UNKNOWN }

  /** 状态分档：不认识的状态（新加了没分档、库里写了别的值）不算终态 */
  static Kind classify(String status) {
    FundTxStatus s;
    try {
      s = FundTxStatus.valueOf(status);
    } catch (IllegalArgumentException | NullPointerException e) {
      return Kind.UNKNOWN;
    }
    if (ACTIVE.contains(s)) return Kind.ACTIVE;
    if (TERMINAL.contains(s)) return Kind.TERMINAL;
    return Kind.UNKNOWN;
  }

  /**
   * 判定（只报告模式下也算，写进报告；关掉只报告后就是让类红的理由）。
   *
   * @param baseline 存量名单：类名 → 表名 → 最多留几行
   */
  static List<String> problems(String cls, Leftover left, Map<String, Map<String, Integer>> baseline) {
    List<String> out = new ArrayList<>();
    Map<String, Integer> allowed = baseline.get(cls);
    // 进行中的资金单：默认一张都不许留；只有量存量时超过 10 个类（主会话定）才进名单（键 ACTIVE_KEY），同样只许变短
    int activeAllowed = allowed == null ? 0 : allowed.getOrDefault(ACTIVE_KEY, 0);
    if (left.activeFundTx().size() > activeAllowed) {
      for (String r : left.activeFundTx()) out.add("fund_tx 留下进行中的资金单（会被别的类的任务捡走）：" + r);
    }
    for (String r : left.unknownStatus()) out.add("fund_tx 留下状态没分档的资金单（新状态要在 LeftoverRowsGuard 里分进行中 / 终态）：" + r);
    for (String t : TABLES) {
      int n = left.counts().getOrDefault(t, 0);
      if (n == 0) continue;
      if (allowed == null) {
        out.add(t + " 留下 " + n + " 行（插了没删；这个类不在存量名单里）");
      } else if (n > allowed.getOrDefault(t, 0)) {
        out.add(t + " 留下 " + n + " 行，超过存量名单登记的 " + allowed.getOrDefault(t, 0) + " 行（名单只许变短）");
      }
    }
    // 名单条目不再命中：登记了能留、这次一行都没留——删掉名单里这一项（只许变短，不留空条目）
    if (allowed != null) {
      for (var e : allowed.entrySet()) {
        int now = ACTIVE_KEY.equals(e.getKey()) ? left.activeFundTx().size() : left.counts().getOrDefault(e.getKey(), 0);
        if (e.getValue() > 0 && now == 0) out.add("存量名单的 " + e.getKey() + "（" + e.getValue() + " 行）这次一行都没留，删掉 LeftoverRowsBaseline 里这一项");
      }
    }
    return out;
  }

  /** 报告一行：类名、每张表各留几行（按 {@link #TABLES} 的顺序）、进行中的资金单、没分档的资金单（制表符分隔） */
  static String reportLine(String cls, Leftover left) {
    StringBuilder b = new StringBuilder(cls);
    for (String t : TABLES) b.append('\t').append(left.counts().getOrDefault(t, 0));
    b.append('\t').append(String.join(";", left.activeFundTx()));
    b.append('\t').append(String.join(";", left.unknownStatus()));
    return b.toString();
  }

  private static synchronized void report(String cls, Leftover left) throws IOException {
    Files.createDirectories(REPORT.getParent());
    boolean fresh = !Files.exists(REPORT);
    String header = fresh ? "class\t" + String.join("\t", TABLES) + "\tactive_fund_tx\tunknown_status\n" : "";
    Files.writeString(REPORT, header + reportLine(cls, left) + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
  }
}
