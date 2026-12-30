package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.funds.api.FundTxStatus;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** {@link LeftoverRowsGuard} 本身：反例都报得出来、干净的不报；状态全分了档；设了库地址时真的数得到新增的行 */
class LeftoverRowsGuardTest {
  /** 连库的用例要表已建好、运行账号已授权：本类按字母序可能第一个跑（#145 复审 🟡2） */
  @org.junit.jupiter.api.BeforeAll
  static void migrateFirst() {
    if (System.getenv("CRM_DB_URL") != null) TestRows.migrate();
  }

  static final String CLS = "app.crm.x.SomeDbTest";

  static LeftoverRowsGuard.Leftover left(int customer, int staff, int fundTx, List<String> active) {
    Map<String, Integer> c = new LinkedHashMap<>();
    c.put("customer", customer);
    c.put("staff", staff);
    c.put("fund_tx", fundTx);
    return new LeftoverRowsGuard.Leftover(c, active, List.of());
  }

  @Test
  @DisplayName("反例①：留一张待付款出金单 → 报（硬规则，名单外的类）；终态的不算进行中")
  void activeFundTxReported() {
    List<String> p = LeftoverRowsGuard.problems(CLS, left(0, 0, 1, List.of("7 WITHDRAW WAIT_PAYMENT")), Map.of());
    assertThat(p).contains("fund_tx 留下进行中的资金单（会被别的类的任务捡走）：7 WITHDRAW WAIT_PAYMENT");
  }

  @Test
  @DisplayName("反例②：名单外的类留一个客户 → 报；什么都没留 → 不报")
  void customerOutsideBaselineReported() {
    assertThat(LeftoverRowsGuard.problems(CLS, left(1, 0, 0, List.of()), Map.of()))
        .containsExactly("customer 留下 1 行（插了没删；这个类不在存量名单里）");
    assertThat(LeftoverRowsGuard.problems(CLS, left(0, 0, 0, List.of()), Map.of())).isEmpty();
  }

  @Test
  @DisplayName("名单里的类：不超过登记的行数不报，超过就报；进行中的资金单名单没登记就照报")
  void baselineOnlyShrinks() {
    Map<String, Map<String, Integer>> base = Map.of(CLS, Map.of("customer", 2, "fund_tx", 3));
    assertThat(LeftoverRowsGuard.problems(CLS, left(2, 0, 3, List.of()), base)).isEmpty();
    assertThat(LeftoverRowsGuard.problems(CLS, left(3, 0, 3, List.of()), base))
        .containsExactly("customer 留下 3 行，超过存量名单登记的 2 行（名单只许变短）");
    assertThat(LeftoverRowsGuard.problems(CLS, left(2, 1, 3, List.of()), base))
        .containsExactly("staff 留下 1 行，超过存量名单登记的 0 行（名单只许变短）");
    assertThat(LeftoverRowsGuard.problems(CLS, left(2, 0, 1, List.of("9 TRANSFER_IN PENDING")), base))
        .containsExactly("fund_tx 留下进行中的资金单（会被别的类的任务捡走）：9 TRANSFER_IN PENDING");
    Map<String, Map<String, Integer>> withActive = Map.of(CLS, Map.of("fund_tx", 3, LeftoverRowsGuard.ACTIVE_KEY, 1));
    assertThat(LeftoverRowsGuard.problems(CLS, left(0, 0, 1, List.of("9 TRANSFER_IN PENDING")), withActive)).isEmpty();
    assertThat(LeftoverRowsGuard.problems(CLS, left(0, 0, 2, List.of("9 X PENDING", "10 X PAYING")), withActive)).hasSize(2);
  }

  @Test
  @DisplayName("名单条目不再命中就报：登记了 customer 2 行、这次一行没留 → 要删这一项；进行中的上限同样")
  void staleEntryReported() {
    Map<String, Map<String, Integer>> base = Map.of(CLS, Map.of("customer", 2, "fund_tx", 3, LeftoverRowsGuard.ACTIVE_KEY, 1));
    assertThat(LeftoverRowsGuard.problems(CLS, left(0, 0, 3, List.of("9 X PENDING")), base))
        .containsExactly("存量名单的 customer（2 行）这次一行都没留，删掉 LeftoverRowsBaseline 里这一项");
    assertThat(LeftoverRowsGuard.problems(CLS, left(1, 0, 3, List.of()), base))
        .containsExactly("存量名单的 fund_tx_active（1 行）这次一行都没留，删掉 LeftoverRowsBaseline 里这一项");
  }

  @Test
  @DisplayName("每个资金单状态都分了档（进行中 / 终态不重叠、合起来是全部）；不认识的状态不算终态")
  void everyStatusClassified() {
    assertThat(EnumSet.copyOf(LeftoverRowsGuard.ACTIVE)).doesNotContainAnyElementsOf(LeftoverRowsGuard.TERMINAL);
    EnumSet<FundTxStatus> all = EnumSet.copyOf(LeftoverRowsGuard.ACTIVE);
    all.addAll(LeftoverRowsGuard.TERMINAL);
    assertThat(all).isEqualTo(EnumSet.allOf(FundTxStatus.class));
    assertThat(LeftoverRowsGuard.classify("WAIT_PAYMENT")).isEqualTo(LeftoverRowsGuard.Kind.ACTIVE);
    assertThat(LeftoverRowsGuard.classify("DONE")).isEqualTo(LeftoverRowsGuard.Kind.TERMINAL);
    assertThat(LeftoverRowsGuard.classify("SOMETHING_NEW")).isEqualTo(LeftoverRowsGuard.Kind.UNKNOWN);
    assertThat(LeftoverRowsGuard.problems(CLS, new LeftoverRowsGuard.Leftover(Map.of("fund_tx", 1), List.of(), List.of("5 X SOMETHING_NEW")),
        Map.of(CLS, Map.of("fund_tx", 1)))).hasSize(1);
  }

  @Test
  @DisplayName("判定打开了；名单只许变短：条目数、总行数不超过冻结时；类都还在、键只有三张表和进行中上限、数都 > 0；FundListPermTest 不在名单")
  void baselineFrozenAndShrinkOnly() throws Exception {
    assertThat(LeftoverRowsGuard.REPORT_ONLY).isFalse();
    Map<String, Map<String, Integer>> rows = LeftoverRowsBaseline.ROWS;
    assertThat(rows.size()).as("名单条目只许变少").isLessThanOrEqualTo(LeftoverRowsBaseline.FROZEN_ENTRIES);
    assertThat(rows.values().stream().flatMap(m -> m.values().stream()).mapToInt(Integer::intValue).sum()).as("名单总行数只许变少")
        .isLessThanOrEqualTo(LeftoverRowsBaseline.FROZEN_TOTAL);
    for (var e : rows.entrySet()) {
      Class.forName(e.getKey()); // 类改名、删了：名单要跟着删
      assertThat(e.getValue()).as(e.getKey()).isNotEmpty();
      assertThat(e.getValue().keySet()).as(e.getKey()).isSubsetOf("customer", "staff", "fund_tx", "review_scope", LeftoverRowsGuard.ACTIVE_KEY);
      assertThat(e.getValue().values()).as(e.getKey()).allMatch(n -> n > 0);
    }
    assertThat(rows).doesNotContainKey("app.crm.admin.auth.FundListPermTest");
  }

  /** 读逐条冻结的名单（test resources 的 arch/leftover-rows-frozen.txt） */
  static Map<String, Map<String, Integer>> frozenEntries() throws Exception {
    Map<String, Map<String, Integer>> out = new java.util.TreeMap<>();
    try (var in = LeftoverRowsGuardTest.class.getResourceAsStream("/arch/leftover-rows-frozen.txt")) {
      for (String line : new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).split("\n")) {
        if (line.isBlank() || line.startsWith("#")) continue;
        String[] parts = line.trim().split(" ");
        Map<String, Integer> kv = new java.util.LinkedHashMap<>();
        for (int i = 1; i < parts.length; i++) {
          String[] p = parts[i].split("=");
          kv.put(p[0], Integer.parseInt(p[1]));
        }
        out.put(parts[0], kv);
      }
    }
    return out;
  }

  /** 名单比冻结时多出来的地方：新类、新键、单条调大；空表示没变大 */
  static List<String> grownEntries(Map<String, Map<String, Integer>> rows, Map<String, Map<String, Integer>> frozen) {
    List<String> out = new java.util.ArrayList<>();
    for (var e : new java.util.TreeMap<>(rows).entrySet()) {
      Map<String, Integer> was = frozen.get(e.getKey());
      if (was == null) {
        out.add(e.getKey() + "：冻结时不在名单（新类要自己删干净，不能进名单）");
        continue;
      }
      e.getValue().forEach((k, n) -> {
        Integer before = was.get(k);
        if (before == null) out.add(e.getKey() + " " + k + "：冻结时没有这一项");
        else if (n > before) out.add(e.getKey() + " " + k + "：" + n + " > 冻结时 " + before);
      });
    }
    return out;
  }

  @Test
  @DisplayName("名单逐条只许变小（#145 复审）：每个类、每个键的数 ≤ arch/leftover-rows-frozen.txt 里的；新类、新键、单条调大都报；冻结文件的条目数、合计和 FROZEN_ENTRIES、FROZEN_TOTAL 正好相等")
  void baselineEntriesFrozen() throws Exception {
    Map<String, Map<String, Integer>> frozen = frozenEntries();
    // #145 复审 🟡A：冻结文件和两个常量必须相等（不留余量）——名单和冻结文件一起调高也要连带改常量，代码审查看得见
    assertThat(frozen.size()).as("冻结文件条目数 == FROZEN_ENTRIES").isEqualTo(LeftoverRowsBaseline.FROZEN_ENTRIES);
    assertThat(frozen.values().stream().flatMap(m -> m.values().stream()).mapToInt(Integer::intValue).sum())
        .as("冻结文件合计 == FROZEN_TOTAL").isEqualTo(LeftoverRowsBaseline.FROZEN_TOTAL);
    assertThat(grownEntries(LeftoverRowsBaseline.ROWS, frozen)).isEmpty();
  }

  @Test
  @DisplayName("绕过用例：总数不变、只把一条调大（别处调小凑平）也要报；新类、已有类加新键都报；调小、删条不报")
  void grownEntriesBypasses() {
    Map<String, Map<String, Integer>> frozen = Map.of("A", Map.of("customer", 5, "staff", 3), "B", Map.of("customer", 2));
    assertThat(grownEntries(Map.of("A", Map.of("customer", 6, "staff", 2), "B", Map.of("customer", 2)), frozen)).hasSize(1);
    assertThat(grownEntries(Map.of("A", Map.of("customer", 5, "staff", 3), "C", Map.of("customer", 1)), frozen)).hasSize(1);
    assertThat(grownEntries(Map.of("B", Map.of("customer", 2, "fund_tx", 1)), frozen)).hasSize(1);
    assertThat(grownEntries(Map.of("A", Map.of("customer", 4)), frozen)).isEmpty();
    assertThat(grownEntries(Map.of(), frozen)).isEmpty();
  }

  @Test
  @DisplayName("#145 复审 🟡B：能删的都删只放过只增表触发器（1644 / 45000）和外键挡住（1451），锁等待超时、死锁、别的 SIGNAL 都不算")
  void keptOnPurposeOnlyAppendOnlyAndFk() {
    assertThat(TestRows.keptOnPurpose(new java.sql.SQLException("perf_event is append-only", "45000", 1644))).isTrue();
    assertThat(TestRows.keptOnPurpose(new java.sql.SQLException("fk", "23000", 1451))).isTrue();
    assertThat(TestRows.keptOnPurpose(new java.sql.SQLException("lock wait", "HY000", 1205))).isFalse();
    assertThat(TestRows.keptOnPurpose(new java.sql.SQLException("deadlock", "40001", 1213))).isFalse();
    assertThat(TestRows.keptOnPurpose(new java.sql.SQLException("other signal", "22012", 1644))).isFalse();
  }

  @Test
  @DisplayName("#145 复审 🟡B 连库：子表触发器报 45000 → 这行留下、不抛；同一张子表触发器换成别的错（22012）→ deleteDeletableSince 抛出")
  void deleteDeletableSinceRethrowsOtherErrors() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("CRM_DB_URL") != null, "要连测试库");
    String t = "lr_probe_" + Long.toHexString(System.nanoTime());
    try (java.sql.Connection c = TestRows.connectMigrate(); java.sql.Statement st = c.createStatement()) {
      st.execute("CREATE TABLE " + t + " (id BIGINT PRIMARY KEY AUTO_INCREMENT, rs_id BIGINT UNSIGNED NOT NULL,"
          + " CONSTRAINT fk_" + t + " FOREIGN KEY (rs_id) REFERENCES review_scope (id)) ENGINE=InnoDB");
      try {
        for (String state : List.of("45000", "22012")) {
          st.execute("DROP TRIGGER IF EXISTS trg_" + t);
          st.execute("CREATE TRIGGER trg_" + t + " BEFORE DELETE ON " + t + " FOR EACH ROW SIGNAL SQLSTATE '" + state + "' SET MESSAGE_TEXT = 'probe " + state + "'");
          LeftoverRowsGuard.Marks marks = TestRows.mark();
          st.execute("INSERT INTO review_scope (order_type, order_no, kind, role, status, created_at) VALUES ('PROBE', '" + t + "', 'CHAIN_QUOTA', 'CHAIN', 'RELEASED', NOW(3))");
          st.execute("INSERT INTO " + t + " (rs_id) SELECT MAX(id) FROM review_scope");
          try {
            if (state.equals("45000")) {
              LeftoverRowsGuard.Leftover after = TestRows.deleteDeletableSince(marks);
              assertThat(after.counts().get("review_scope")).as("只增表触发器挡住：留下 1 行").isEqualTo(1);
            } else {
              org.assertj.core.api.Assertions.assertThatThrownBy(() -> TestRows.deleteDeletableSince(marks))
                  .isInstanceOf(IllegalStateException.class).hasMessageContaining("probe 22012");
            }
          } finally {
            st.execute("DROP TRIGGER IF EXISTS trg_" + t);
            st.execute("DELETE FROM " + t);
            st.execute("DELETE FROM review_scope WHERE order_no = '" + t + "'");
          }
        }
      } finally {
        st.execute("DROP TABLE IF EXISTS " + t);
      }
    }
  }

  @Test
  @DisplayName("报告一行：类名、三张表行数、进行中的资金单，制表符分隔")
  void reportLine() {
    assertThat(LeftoverRowsGuard.reportLine(CLS, left(1, 0, 2, List.of("7 WITHDRAW WAIT_PAYMENT"))))
        .isEqualTo(CLS + "\t1\t0\t2\t0\t7 WITHDRAW WAIT_PAYMENT\t");
    assertThat(LeftoverRowsGuard.TABLES).containsExactly("customer", "staff", "fund_tx", "review_scope");
  }

  @Test
  @DisplayName("返佣在审登记 review_scope 也核（#130 ②）：名单外的类留一行要报，名单内不超不报")
  void reviewScopeReported() {
    Map<String, Integer> c = new LinkedHashMap<>(Map.of("customer", 0, "staff", 0, "fund_tx", 0, "review_scope", 2));
    LeftoverRowsGuard.Leftover l = new LeftoverRowsGuard.Leftover(c, List.of(), List.of());
    assertThat(LeftoverRowsGuard.problems(CLS, l, Map.of())).singleElement().asString().contains("review_scope 留下 2 行");
    assertThat(LeftoverRowsGuard.problems(CLS, l, Map.of(CLS, Map.of("review_scope", 2)))).isEmpty();
    assertThat(LeftoverRowsGuard.problems(CLS, l, Map.of(CLS, Map.of("review_scope", 1)))).singleElement().asString().contains("超过存量名单");
  }

  @Test
  @DisplayName("库还没迁移（运行账号连库报 1044）：开始值每张表都按 0 记、照样核；别的连库错不核")
  void beforeMigrationCountsFromZero() {
    LeftoverRowsGuard.Marks m = LeftoverRowsGuard.beforeMigration(new java.sql.SQLException("Access denied for user", "42000", 1044));
    assertThat(m).isNotNull();
    assertThat(m.maxIds()).containsExactly(Map.entry("customer", 0L), Map.entry("staff", 0L), Map.entry("fund_tx", 0L), Map.entry("review_scope", 0L));
    assertThat(LeftoverRowsGuard.beforeMigration(new java.sql.SQLException("Communications link failure", "08S01", 0))).isNull();
    assertThat(LeftoverRowsGuard.beforeMigration(new java.sql.SQLException("Access denied", "28000", 1045))).isNull();
  }

  @Test
  @DisplayName("#256 审查 🟡5：TestRows.mark 在表还没建（1146）时也按全 0 记，和守卫口径一致（排第一的类结束时照样删掉自己造的行）；别的错返回 null、不删")
  void testRowsMarkBeforeMigration() {
    LeftoverRowsGuard.Marks m = TestRows.beforeMigration(new java.sql.SQLException("Table 'crm_test.customer' doesn't exist", "42S02", 1146));
    assertThat(m).isNotNull();
    assertThat(m.maxIds()).containsExactly(Map.entry("customer", 0L), Map.entry("staff", 0L), Map.entry("fund_tx", 0L), Map.entry("review_scope", 0L));
    assertThat(TestRows.beforeMigration(new java.sql.SQLException("Communications link failure", "08S01", 0))).isNull();
    assertThat(TestRows.beforeMigration(new java.sql.SQLException("Access denied", "28000", 1045))).isNull();
  }

  /** 目录里往守卫那 4 张表插行的迁移脚本（文件名：语句） */
  static List<String> seedHits(java.nio.file.Path dir) throws java.io.IOException {
    List<String> hits = new java.util.ArrayList<>();
    try (var st = java.nio.file.Files.list(dir)) {
      for (java.nio.file.Path f : st.filter(x -> x.getFileName().toString().endsWith(".sql")).sorted().toList()) {
        // 不用正则（读生产代码的测试不用正则）：换行、制表、反引号都换成空格，再把连续空格并成一个
        String sql = java.nio.file.Files.readString(f).toLowerCase(java.util.Locale.ROOT).replace('`', ' ').replace('\n', ' ').replace('\r', ' ').replace('\t', ' ');
        while (sql.contains("  ")) sql = sql.replace("  ", " ");
        for (String t : LeftoverRowsGuard.TABLES) {
          for (String verb : new String[] {"insert into ", "insert ignore into ", "replace into "}) {
            if (sql.contains(verb + t + " ") || sql.contains(verb + t + "(")) hits.add(f.getFileName() + "：" + verb + t);
          }
        }
      }
    }
    return hits;
  }

  @Test
  @DisplayName("按 0 删的前提：迁移脚本不往 customer、staff、fund_tx、review_scope 插行（插了的话，排第一的类按 0 删会删掉迁移自带的行）")
  void migrationsSeedNoGuardedRows() throws java.io.IOException {
    java.nio.file.Path dir = java.nio.file.Path.of("src/main/resources/db/migration");
    try (var st = java.nio.file.Files.list(dir)) {
      assertThat(st.filter(x -> x.getFileName().toString().endsWith(".sql")).count()).as("找到迁移脚本").isGreaterThan(60);
    }
    assertThat(seedHits(dir)).isEmpty();
  }

  @Test
  @DisplayName("绕过：换行、反引号、大小写、INSERT IGNORE / REPLACE、表名后直接跟括号都认得出；别的表（customer_tag、staff_role）不算")
  void seedHitsBypass(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws java.io.IOException {
    java.nio.file.Files.writeString(dir.resolve("V1__a.sql"), "INSERT INTO\n  `staff` (id) VALUES (1);");
    java.nio.file.Files.writeString(dir.resolve("V2__b.sql"), "insert ignore into customer(id) values (1);");
    java.nio.file.Files.writeString(dir.resolve("V3__c.sql"), "REPLACE\tINTO fund_tx (id) VALUES (1);");
    java.nio.file.Files.writeString(dir.resolve("V4__d.sql"), "INSERT INTO customer_tag (id) VALUES (1); INSERT INTO staff_role (id) VALUES (1);");
    assertThat(seedHits(dir)).containsExactly("V1__a.sql：insert into staff", "V2__b.sql：insert ignore into customer", "V3__c.sql：replace into fund_tx");
  }

  @Test
  @DisplayName("crm-app 的 surefire 按类名字母序跑（按 id 区间归属留行，顺序要固定）")
  void runOrderFixed() throws Exception {
    String pom = java.nio.file.Files.readString(java.nio.file.Path.of("pom.xml"));
    assertThat(pom).contains("<runOrder>alphabetical</runOrder>");
  }

  @Test
  @DisplayName("设了库地址时实际连库：开始值之后插一个客户、一张待付款出金单，数得到 1 / 1 并列出那张单（事务里做，最后回滚不留行）")
  void countsRealRows() throws Exception {
    if (System.getenv("CRM_DB_URL") == null) return; // 没起库只跑单元测试时不核；CI 的 backend job 有库
    try (Connection c = SharedRowsGuard.connect()) {
      c.setAutoCommit(false);
      try {
        LeftoverRowsGuard.Marks before = LeftoverRowsGuard.marks(c);
        LocalDateTime now = LocalDateTime.now();
        long customerId;
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, sales_id,"
            + " ref_source, created_at, updated_at) VALUES ('LRG0001', 'lrg@example.test', 'lrg@example.test', 'lrg', 'x', 'CN', 'ACTIVE', NULL, '自然流量', ?, ?)",
            Statement.RETURN_GENERATED_KEYS)) {
          ps.setObject(1, now);
          ps.setObject(2, now);
          ps.executeUpdate();
          try (ResultSet rs = ps.getGeneratedKeys()) {
            rs.next();
            customerId = rs.getLong(1);
          }
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, created_at, updated_at)"
            + " VALUES ('LRG-W-1', 'WITHDRAW', 'WAIT_PAYMENT', ?, 1.00, 'MAIN', ?, ?)")) {
          ps.setLong(1, customerId);
          ps.setObject(2, now);
          ps.setObject(3, now);
          ps.executeUpdate();
        }
        LeftoverRowsGuard.Leftover l = LeftoverRowsGuard.leftover(c, before);
        assertThat(l.counts()).containsEntry("customer", 1).containsEntry("staff", 0).containsEntry("fund_tx", 1);
        assertThat(l.activeFundTx()).singleElement().asString().endsWith(" WITHDRAW WAIT_PAYMENT");
        // 名单外的类：进行中的那张单一条、客户 1 行一条、资金单 1 行一条
        assertThat(LeftoverRowsGuard.problems(getClass().getName(), l, Map.of())).hasSize(3)
            .anyMatch(x -> x.startsWith("fund_tx 留下进行中的资金单")).contains("customer 留下 1 行（插了没删；这个类不在存量名单里）");
      } finally {
        c.rollback();
      }
    }
  }

  @Test
  @DisplayName("TestRows 清理（设了库地址时实际连库）：记下开始值后造一个员工、他名下的客户、客户的待付款出金单和单上的挂起原因，"
      + "deleteSince 连子表一起删，删完三张表一行不留、挂起原因也没了")
  void testRowsDeletesWithChildren() throws Exception {
    if (System.getenv("CRM_DB_URL") == null) return;
    LeftoverRowsGuard.Marks m = TestRows.mark();
    assertThat(m).as("设了 CRM_DB_URL 却记不到开始值").isNotNull();
    long fundTxId;
    try (Connection c = TestRows.connectMigrate(); Statement st = c.createStatement()) {
      st.executeUpdate("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at)"
          + " SELECT 'trs@example.test', 'trs@example.test', 'trs', id, 'ACTIVE', 'x', UTC_TIMESTAMP(3) FROM role ORDER BY id LIMIT 1", Statement.RETURN_GENERATED_KEYS);
      long staffId = key(st);
      st.executeUpdate("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, sales_id, ref_source, created_at, updated_at)"
          + " VALUES ('TRS0001', 'trs-c@example.test', 'trs-c@example.test', 'trs', 'x', 'CN', 'ACTIVE', " + staffId + ", '自然流量', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))",
          Statement.RETURN_GENERATED_KEYS);
      long customerId = key(st);
      st.executeUpdate("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, created_at, updated_at)"
          + " VALUES ('TRS-W-1', 'WITHDRAW', 'WAIT_PAYMENT', " + customerId + ", 1.00, 'MAIN', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", Statement.RETURN_GENERATED_KEYS);
      fundTxId = key(st);
      st.executeUpdate("INSERT INTO payout_suspend (fund_tx_id, reason, added_at_utc) VALUES (" + fundTxId + ", 'RISK', UTC_TIMESTAMP(3))");
    }
    LeftoverRowsGuard.Leftover after = TestRows.deleteSince(m);
    assertThat(after.counts().values()).allMatch(n -> n == 0);
    try (Connection c = TestRows.connectMigrate(); Statement st = c.createStatement();
        ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM payout_suspend WHERE fund_tx_id = " + fundTxId)) {
      rs.next();
      assertThat(rs.getInt(1)).isZero();
    }
  }

  static long key(Statement st) throws Exception {
    try (ResultSet rs = st.getGeneratedKeys()) {
      rs.next();
      return rs.getLong(1);
    }
  }
}
