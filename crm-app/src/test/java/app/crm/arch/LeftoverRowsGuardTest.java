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
    assertThat(LeftoverRowsGuard.problems(CLS, left(0, 1, 0, List.of()), base))
        .containsExactly("staff 留下 1 行，超过存量名单登记的 0 行（名单只许变短）");
    assertThat(LeftoverRowsGuard.problems(CLS, left(0, 0, 1, List.of("9 TRANSFER_IN PENDING")), base)).hasSize(1);
    Map<String, Map<String, Integer>> withActive = Map.of(CLS, Map.of("fund_tx", 3, LeftoverRowsGuard.ACTIVE_KEY, 1));
    assertThat(LeftoverRowsGuard.problems(CLS, left(0, 0, 1, List.of("9 TRANSFER_IN PENDING")), withActive)).isEmpty();
    assertThat(LeftoverRowsGuard.problems(CLS, left(0, 0, 2, List.of("9 X PENDING", "10 X PAYING")), withActive)).hasSize(2);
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
  @DisplayName("名单只许变短：第 1 步只报告模式下名单是空的（量完存量第 2 步再冻结）")
  void baselineEmptyInReportOnlyStep() {
    assertThat(LeftoverRowsGuard.REPORT_ONLY).isTrue();
    assertThat(LeftoverRowsBaseline.ROWS).isEmpty();
  }

  @Test
  @DisplayName("报告一行：类名、三张表行数、进行中的资金单，制表符分隔")
  void reportLine() {
    assertThat(LeftoverRowsGuard.reportLine(CLS, left(1, 0, 2, List.of("7 WITHDRAW WAIT_PAYMENT"))))
        .isEqualTo(CLS + "\t1\t0\t2\t7 WITHDRAW WAIT_PAYMENT\t");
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
}
