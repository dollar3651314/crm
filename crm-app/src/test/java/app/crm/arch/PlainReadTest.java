package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.arch.LockOrder.Registry;
import app.crm.arch.LockOrder.Result;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 加锁前后的普通读（LockOrder 规则 8～11；规则原文和怎么查在 {@link LockOrder} 文件头）。
 * 外包同类第 2 次（B4-1 第 2 轮契约 C-4 偶发 409、B4-3 第 1 轮调账处理器），按 C165 ③ 改成机器检查：
 * 先对生产代码跑（必须没有问题），再用 {@code archfixture/plainread/} 的夹具核对每条规则报得出、正例不报、登记表不能整体放宽。
 */
class PlainReadTest {
  static final Path FIXTURES = Path.of("src/test/java");

  /** 夹具目录（archfixture/plainread/xxx）里的源码，键是相对 src/test/java 的路径 */
  static Map<String, String> fixture(String dir) throws IOException {
    Map<String, String> out = new TreeMap<>();
    Path root = FIXTURES.resolve("archfixture/plainread/" + dir);
    try (Stream<Path> files = Files.walk(root)) {
      for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
        out.put(FIXTURES.relativize(f).toString().replace('\\', '/'), Files.readString(f));
      }
    }
    return out;
  }

  /** 夹具里第一处含 marker 的"文件:行" */
  static String at(String dir, String file, String marker) throws IOException {
    String rel = "archfixture/plainread/" + dir + "/" + file;
    List<String> lines = Files.readAllLines(FIXTURES.resolve(rel));
    for (int i = 0; i < lines.size(); i++) if (lines.get(i).contains(marker)) return rel + ":" + (i + 1);
    throw new AssertionError(rel + " 里没有 " + marker);
  }

  static Registry reg(Map<String, String> sites, Map<String, String> readOk) {
    return new Registry(LockOrder.ORDER, sites, Map.of(), Map.of(), LockOrder.SUBJECT_LOCKERS, readOk);
  }

  static Result run(String dir, Registry reg) throws IOException {
    Result r = LockOrder.analyze(fixture(dir), LockOrderTest.classpath(), reg);
    assertThat(r.problems()).as("夹具本身按全局锁顺序加锁（只测普通读规则）").isEmpty();
    return r;
  }

  /** 正好有一条同时含这些片段的 */
  static void has(Result r, String... parts) {
    assertThat(r.plainReads()).as("应该有一条同时含 %s", List.of(parts)).filteredOn(p -> Stream.of(parts).allMatch(p::contains)).hasSize(1);
  }

  @Test
  @DisplayName("crm-app 生产代码：事务里加锁后不用普通读拿会变的字段，审批处理器 lockSubject 只用加锁读（加锁前普通读同类第 2 次，C165 ③）")
  void 生产代码加锁前后不用普通读() throws IOException {
    Result r = LockOrder.analyze(LockOrderTest.read(LockOrderTest.MAIN), LockOrderTest.classpath(), Registry.production());
    assertThat(r.plainReads()).as("加锁前后普通读检查（规则 8～11，改法见每条报错）").isEmpty();
    assertThat(r.readSites()).as("至少扫到了现有的普通读（路径没写错）").isGreaterThanOrEqualTo(100);
  }

  @Test
  @DisplayName("反例 1（B4-3 第 1 轮调账处理器原样）：lockSubject 里普通读业务单 → 规则 10；先普通读再加锁 → 规则 9；快照定下后加锁再普通读 → 规则 8")
  void 反例_调账处理器() throws IOException {
    Result r = run("b43", reg(Map.of("archfixture.plainread.b43.TransferFx#lock", "资金单"),
        Map.of("archfixture.plainread.b43.Center#approve → archfixture.plainread.b43.ApprovalRepoFx#peek", "夹具：只用类型码")));
    String detail = at("b43", "AdjustmentHandlerFx.java", "READ-DETAIL");
    String row = at("b43", "AdjustmentHandlerFx.java", "READ-ROW");
    String lock = at("b43", "AdjustmentHandlerFx.java", "LOCK-FUND");
    has(r, LockOrder.R_SUBJECT, detail, "archfixture.plainread.b43.AdjustmentHandlerFx#lockSubject", "改法");
    has(r, LockOrder.R_SUBJECT, row, "AdjustmentServiceFx#lockRow");
    has(r, LockOrder.R_PEEK, detail, lock, "fund_tx");
    has(r, LockOrder.R_SNAPSHOT, lock, row, "改法");
    has(r, LockOrder.R_SNAPSHOT, lock, detail);
    assertThat(r.plainReads()).hasSize(5);
  }

  @Test
  @DisplayName("反例 2（B4-1 第 2 轮改前 applyPayoutInTx 原样）：事务里先普通读出金单、再锁，transition 再普通读 → 规则 9 + 规则 8")
  void 反例_出金先普通读再加锁() throws IOException {
    Result r = run("b41", reg(Map.of("archfixture.plainread.b41.WithdrawalRepoFx#lockForUpdate", "出金单"), Map.of()));
    String peek = at("b41", "PayoutFx.java", "READ-PEEK");
    String lock = at("b41", "PayoutFx.java", "LOCK-WD");
    String transition = at("b41", "PayoutFx.java", "READ-TRANSITION");
    has(r, LockOrder.R_PEEK, peek, lock, "fund_tx", "改法");
    has(r, LockOrder.R_SNAPSHOT, peek, lock, transition, "FundsFx#transition");
    assertThat(r.plainReads()).hasSize(2);
  }

  @Test
  @DisplayName("反例：lockSubject 只用普通读拿业务单、不加锁 → 规则 10")
  void 反例_处理器不加锁只普通读() throws IOException {
    Result r = run("subject", reg(Map.of(), Map.of()));
    has(r, LockOrder.R_SUBJECT, at("subject", "MtOwnerHandlerFx.java", "READ-SUBJECT"), "ib_owner_request", "MtOwnerHandlerFx#lockSubject");
    assertThat(r.plainReads()).hasSize(1);
  }

  static final Map<String, String> GOOD_OK = Map.of(
      "archfixture.plainread.good.CenterOk#approve → archfixture.plainread.good.CenterOk#peek", "夹具：只用类型码、关联单号",
      "archfixture.plainread.good.WithdrawHandlerOk#lockSubject → archfixture.plainread.good.WithdrawalRepoOk#byId", "夹具：只拿客户号");

  @Test
  @DisplayName("正例：B4-1 修好后的写法、出金处理器的写法、快照后普通读没锁的配置表，都不报")
  void 正例() throws IOException {
    Result r = run("good", reg(Map.of("archfixture.plainread.good.WithdrawalRepoOk#lockForUpdate", "出金单"), GOOD_OK));
    assertThat(r.plainReads()).isEmpty();
    assertThat(r.readSites()).isEqualTo(5);
  }

  @Test
  @DisplayName("正例去掉登记就报：登记名单只放过登记的那次调用，不是整体放宽（去掉出金处理器那条 → 规则 9、10 报）")
  void 正例去掉登记就报() throws IOException {
    Map<String, String> ok = new LinkedHashMap<>(GOOD_OK);
    ok.remove("archfixture.plainread.good.WithdrawHandlerOk#lockSubject → archfixture.plainread.good.WithdrawalRepoOk#byId");
    Result r = run("good", reg(Map.of("archfixture.plainread.good.WithdrawalRepoOk#lockForUpdate", "出金单"), ok));
    has(r, LockOrder.R_SUBJECT, "WithdrawHandlerOk#lockSubject");
    has(r, LockOrder.R_PEEK, "fund_tx");
    assertThat(r.plainReads()).hasSize(2);
  }

  @Test
  @DisplayName("规则 11 反例：PLAIN_READ_OK 登记了不存在的调用、原因是空的")
  void 登记表过期() throws IOException {
    Map<String, String> ok = new LinkedHashMap<>(GOOD_OK);
    ok.put("archfixture.plainread.good.CenterOk#gone → archfixture.plainread.good.CenterOk#peek", "原因");
    ok.put("archfixture.plainread.good.CenterOk#approve → archfixture.plainread.good.CenterOk#peek", " ");
    Result r = run("good", reg(Map.of("archfixture.plainread.good.WithdrawalRepoOk#lockForUpdate", "出金单"), ok));
    has(r, LockOrder.R_READ_OK, "CenterOk#gone", "没有这次调用");
    has(r, LockOrder.R_READ_OK, "CenterOk#approve", "没写原因");
    assertThat(r.plainReads()).hasSize(2);
  }

  @Test
  @DisplayName("生产登记表：每条普通读登记都写了原因，lockSubject 接口在生产代码里")
  void 生产登记表() {
    assertThat(LockOrder.PLAIN_READ_OK.values()).allMatch(v -> v != null && v.length() >= 10);
    assertThat(LockOrder.SUBJECT_LOCKERS).isEqualTo(Set.of("app.crm.approval.api.ApprovalTypeHandler#lockSubject"));
  }
}
