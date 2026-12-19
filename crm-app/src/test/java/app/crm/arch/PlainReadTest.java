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

  static Registry reg(Map<String, String> sites, Map<String, String> readOk, Map<String, String> baseline) {
    return new Registry(LockOrder.ORDER, sites, Map.of(), Map.of(), LockOrder.SUBJECT_LOCKERS, readOk, baseline);
  }

  static Result run(String dir, Registry reg) throws IOException {
    return run(fixture(dir), reg);
  }

  static Result run(Map<String, String> sources, Registry reg) {
    Result r = LockOrder.analyze(sources, LockOrderTest.classpath(), reg);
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
    assertThat(r.plainReads()).as("加锁前后普通读检查（规则 8～12，改法见每条报错；存量名单 PlainReadBaseline 只减不增）").isEmpty();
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

  // ------------------------------------------------------------------ 存量名单（规则 12）

  static final Map<String, String> B41_SITES = Map.of("archfixture.plainread.b41.WithdrawalRepoFx#lockForUpdate", "出金单");
  static final String B41_R9 = "规则9 | 读 archfixture.plainread.b41.WithdrawalRepoFx#byId → 锁 archfixture.plainread.b41.WithdrawalRepoFx#lockForUpdate（fund_tx）";
  static final String B41_R8 = "规则8 | 锁 archfixture.plainread.b41.WithdrawalRepoFx#lockForUpdate（fund_tx）→ 读 archfixture.plainread.b41.FundsFx#transition";

  @Test
  @DisplayName("存量名单：反例 2 的两处都在名单里 → 不报；键不带行号、不带入口")
  void 存量名单冻结() throws IOException {
    Result r = run("b41", reg(B41_SITES, Map.of(), Map.of(B41_R9, PlainReadBaseline.REAL, B41_R8, PlainReadBaseline.REAL)));
    assertThat(r.plainReads()).isEmpty();
  }

  @Test
  @DisplayName("存量只减不增①：名单只冻结了一处，又新增一处违反（transition 加锁后普通读）→ 新的那处报红，报错带键")
  void 存量_新增违反报红() throws IOException {
    Result r = run("b41", reg(B41_SITES, Map.of(), Map.of(B41_R9, PlainReadBaseline.REAL)));
    has(r, LockOrder.R_SNAPSHOT, "存量名单键：" + B41_R8);
    assertThat(r.plainReads()).hasSize(1);
  }

  @Test
  @DisplayName("存量只减不增②：删掉一处存量代码（transition 那一句）而名单不删 → 规则 12 报红，要求删掉这一条")
  void 存量_代码删了名单不删报红() throws IOException {
    Map<String, String> src = new TreeMap<>(fixture("b41"));
    String k = "archfixture/plainread/b41/PayoutFx.java";
    String fixed = src.get(k).replace("    funds.transition(id, \"DONE\");\n", "");
    assertThat(fixed).isNotEqualTo(src.get(k));
    src.put(k, fixed);
    Result r = run(src, reg(B41_SITES, Map.of(), Map.of(B41_R9, PlainReadBaseline.REAL, B41_R8, PlainReadBaseline.REAL)));
    has(r, LockOrder.R_BASELINE, B41_R8, "不再命中", "删掉");
    assertThat(r.plainReads()).hasSize(1);
  }

  @Test
  @DisplayName("存量名单：原因分类必须是四种之一")
  void 存量_分类不对报红() throws IOException {
    Result r = run("b41", reg(B41_SITES, Map.of(), Map.of(B41_R9, PlainReadBaseline.REAL, B41_R8, "以后再说")));
    has(r, LockOrder.R_BASELINE, "以后再说");
    assertThat(r.plainReads()).hasSize(1);
  }

  @Test
  @DisplayName("存量名单只收 staging 9443546 的存量：不超过冻结时的 48 条，不含外包 B4-3 第 1 轮的调账处理器")
  void 存量_名单范围() {
    assertThat(PlainReadBaseline.ENTRIES).hasSizeLessThanOrEqualTo(48);
    assertThat(PlainReadBaseline.ENTRIES.keySet()).noneMatch(k -> k.toLowerCase(java.util.Locale.ROOT).contains("adjustment"));
    assertThat(PlainReadBaseline.ENTRIES.values()).allMatch(PlainReadBaseline.KINDS::contains);
  }
}
