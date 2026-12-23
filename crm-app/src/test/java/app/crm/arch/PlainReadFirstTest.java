package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.arch.LockOrder.Registry;
import app.crm.arch.LockOrder.Result;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 规则 15（{@link LockOrder#R_SNAP_FIRST}）：事务里（{@code @Transactional}、{@code TransactionTemplate} 回调含 REQUIRES_NEW）只要后面有加锁读，
 * 之前任何普通读（不论哪张表）都报。"RR 快照早于加锁"第 7 次（#161 审查 🔴2：撤限制的 REQUIRES_NEW 回调第一句普通读 recon_diff、之后才锁客户行），
 * 规则 8、9 按表比、跨表抓不到 → 按 C165 ③ 改成机器检查。没有登记豁免，PLAIN_READ_OK 登记的普通读照样算（照样定快照）；
 * 上线时的存量冻结在 {@link PlainReadFirstBaseline}（只减不增，crm-arch-plainread#2）。
 * 夹具在 {@code archfixture/plainread/first/}：#161 原样、同表、跨表、经 repo 方法间接读、lambda 里读各一个反例，正例不报。
 */
class PlainReadFirstTest {
  static Result run(String dir) throws IOException {
    Result r = LockOrder.analyze(PlainReadTest.fixture("first/" + dir), LockOrderTest.classpath(),
        new Registry(LockOrder.ORDER, Map.of(), Map.of(), Map.of(), LockOrder.SUBJECT_LOCKERS, Map.of()));
    assertThat(r.problems()).as("夹具本身按全局锁顺序加锁（只测规则 15）").isEmpty();
    return r;
  }

  /** 正好一条规则 15，同时含这些片段 */
  static void only(Result r, String... parts) {
    assertThat(r.snapFirst()).as("规则 15 正好一条").hasSize(1);
    assertThat(r.snapFirst().get(0)).contains(LockOrder.R_SNAP_FIRST).contains(List.of(parts));
  }

  static String at(String dir, String file, String marker) throws IOException {
    return PlainReadTest.at("first/" + dir, file, marker);
  }

  @Test
  @DisplayName("crm-app 生产代码：事务里加锁读之前没有普通读（规则 15；存量名单 PlainReadFirstBaseline 只减不增）")
  void 生产代码加锁读排在普通读之前() throws IOException {
    Result r = LockOrder.analyze(LockOrderTest.read(LockOrderTest.MAIN), LockOrderTest.classpath(), Registry.production());
    assertThat(PlainReadFirstBaseline.problems(r.snapFirst(), PlainReadFirstBaseline.ENTRIES))
        .as("规则 15：快照定下之后才加锁（改法见每条报错）；存量名单只减不增").isEmpty();
    assertThat(r.lockSites()).as("至少扫到了现有的加锁读（路径没写错）").isGreaterThanOrEqualTo(50);
  }

  @Test
  @DisplayName("反例：#161 bb606ba liftTx 原样——REQUIRES_NEW 回调（lambda）第一句普通读 recon_diff，之后 releaseBySystem 锁客户行；事务外那次读不算")
  void 反例_liftTx原样() throws IOException {
    Result r = run("lift");
    only(r, at("lift", "LiftFx.java", "READ-COUNT"), at("lift", "LiftFx.java", "LOCK-CUSTOMER"),
        "规则15 | 读 archfixture.plainread.first.lift.LiftFx#liftIfAllDone → 锁 archfixture.plainread.first.lift.RestrictionsFx#releaseBySystem", "改法");
    assertThat(r.snapFirst().get(0)).doesNotContain(at("lift", "LiftFx.java", "OUTSIDE-TX"));
  }

  @Test
  @DisplayName("反例：同一张表先普通读、再加锁读（规则 9 在 plainReads 里另报）")
  void 反例_同表() throws IOException {
    Result r = run("same");
    only(r, at("same", "SameFx.java", "READ-SAME"), at("same", "SameFx.java", "LOCK-SAME"));
    assertThat(r.plainReads()).anyMatch(p -> p.contains(LockOrder.R_PEEK));
  }

  @Test
  @DisplayName("反例：跨表——普通读 recon_diff、再锁客户行，规则 8、9 都不报，只有规则 15")
  void 反例_跨表() throws IOException {
    Result r = run("cross");
    only(r, at("cross", "CrossFx.java", "READ-CROSS"), at("cross", "CrossFx.java", "LOCK-CROSS"));
    assertThat(r.plainReads()).as("规则 8～10 按表比，跨表抓不到（所以加规则 15）").isEmpty();
  }

  @Test
  @DisplayName("反例：普通读、加锁读都在别的 repo 方法里（沿调用链）")
  void 反例_经repo间接读() throws IOException {
    Result r = run("indirect");
    only(r, at("indirect", "IndirectFx.java", "READ-INDIRECT"), at("indirect", "IndirectFx.java", "LOCK-INDIRECT"),
        "DiffRepoFx#openCount → 锁 archfixture.plainread.first.indirect.CustomerRepoFx#lockForUpdate");
  }

  @Test
  @DisplayName("反例：普通读在 lambda 里（forEach），之后加锁")
  void 反例_lambda里读() throws IOException {
    Result r = run("lambda");
    only(r, at("lambda", "LambdaFx.java", "READ-LAMBDA"), at("lambda", "LambdaFx.java", "LOCK-LAMBDA"));
  }

  @Test
  @DisplayName("正例：先锁再读（#161 改好的写法）、普通读在事务外、读和锁在两个独立事务、事务里只读不锁 → 都不报")
  void 正例() throws IOException {
    Result r = run("good");
    assertThat(r.snapFirst()).isEmpty();
    assertThat(r.readSites()).isGreaterThanOrEqualTo(4);
    assertThat(r.lockSites()).isEqualTo(3);
  }

  static final String LIFT_KEY =
      "规则15 | 读 archfixture.plainread.first.lift.LiftFx#liftIfAllDone → 锁 archfixture.plainread.first.lift.RestrictionsFx#releaseBySystem";

  @Test
  @DisplayName("存量名单：liftTx 那一处在名单里 → 不报；键不带行号、不带入口")
  void 存量名单冻结() throws IOException {
    assertThat(PlainReadFirstBaseline.problems(run("lift").snapFirst(), Map.of(LIFT_KEY, "#1 真问题"))).isEmpty();
  }

  @Test
  @DisplayName("存量只减不增①：名单里没有的命中报红（新增）")
  void 存量_新增命中报红() throws IOException {
    List<String> p = PlainReadFirstBaseline.problems(run("lift").snapFirst(), Map.of());
    assertThat(p).hasSize(1);
    assertThat(p.get(0)).contains("新增命中", "LiftFx.java");
  }

  @Test
  @DisplayName("存量只减不增②：名单里的登记已经不再命中（修掉了没删登记、或名单里多出一条）报红")
  void 存量_不再命中报红() throws IOException {
    String gone = "规则15 | 读 archfixture.Gone#read → 锁 archfixture.Gone#lock";
    List<String> p = PlainReadFirstBaseline.problems(run("lift").snapFirst(), Map.of(LIFT_KEY, "#1 真问题", gone, "#2 待定"));
    assertThat(p).hasSize(1);
    assertThat(p.get(0)).contains(gone, "不再命中", "删掉");
  }

  @Test
  @DisplayName("存量名单：分类必须是\"#编号 真问题 / 待定 / 低风险\"")
  void 存量_分类不对报红() throws IOException {
    List<String> p = PlainReadFirstBaseline.problems(run("lift").snapFirst(), Map.of(LIFT_KEY, "以后再说"));
    assertThat(p).hasSize(1);
    assertThat(p.get(0)).contains("以后再说");
  }

  @Test
  @DisplayName("存量名单范围：不超过冻结时的条数；已修的 #1（审批操作 peek 员工行）、#2（客户撤回 idByRef）不在名单里；分类齐全")
  void 存量_名单范围() {
    assertThat(PlainReadFirstBaseline.ENTRIES).hasSizeLessThanOrEqualTo(PlainReadFirstBaseline.FROZEN);
    assertThat(PlainReadFirstBaseline.FROZEN).isEqualTo(50);
    assertThat(PlainReadFirstBaseline.ENTRIES.keySet()).noneMatch(k -> k.contains("StaffAuthRepo#reviewer ") || k.contains("ApprovalRepo#idByRef"));
    assertThat(PlainReadFirstBaseline.ENTRIES.values()).allMatch(v -> PlainReadFirstBaseline.KIND.matcher(v).matches());
    // #183 审查 🟡3：没有并发复现证据的不判误报；判误报的每一条理由都引了真实存在的 DB 并发用例（crm-rule15-legacy#1）
    assertThat(PlainReadFirstBaseline.evidenceProblems(PlainReadFirstBaseline.FALSE_POSITIVE, java.nio.file.Path.of("src/test/java"))).isEmpty();
    assertThat(PlainReadFirstBaseline.staleReasons(PlainReadFirstBaseline.ENTRIES)).isEmpty();
  }

  @Test
  @DisplayName("存量名单：判误报必须在 FALSE_POSITIVE 里有理由；有理由却没有误报登记的报红")
  void 存量_误报要有理由() throws IOException {
    // 机制用例自带一份理由表（生产名单现在没有误报）
    Map<String, String> reasons = Map.of("5", "理由", "11", "理由", "13", "理由", "19", "理由", "23", "理由", "28", "理由");
    List<String> p = PlainReadFirstBaseline.problems(run("lift").snapFirst(), Map.of(LIFT_KEY, "#99 误报"), reasons);
    assertThat(p).hasSize(1);
    assertThat(p.get(0)).contains("#99", "没有", "理由");
    assertThat(PlainReadFirstBaseline.problems(run("lift").snapFirst(), Map.of(LIFT_KEY, "#5 误报"), reasons)).isEmpty();
    assertThat(PlainReadFirstBaseline.staleReasons(Map.of(LIFT_KEY, "#5 误报"), reasons)).hasSize(5).noneMatch(x -> x.contains("#5 "));
    // 生产理由表里没有的编号判误报报红
    assertThat(PlainReadFirstBaseline.problems(run("lift").snapFirst(), Map.of(LIFT_KEY, "#11 误报"))).hasSize(1);
    // 理由要带证据，证据要真有：没写"证据："、写了但没有"类#方法"、引的方法不存在，都报
    java.nio.file.Path root = java.nio.file.Path.of("src/test/java");
    assertThat(PlainReadFirstBaseline.evidenceProblems(Map.of("5", "走查看过没事"), root)).singleElement().asString().contains("没有", "证据");
    assertThat(PlainReadFirstBaseline.evidenceProblems(Map.of("5", "证据：见 PR 正文"), root)).singleElement().asString().contains("后面没有");
    assertThat(PlainReadFirstBaseline.evidenceProblems(Map.of("5", "证据：StaffRule15DbTest#noSuchMethod"), root)).singleElement().asString()
        .contains("找不到");
    assertThat(PlainReadFirstBaseline.evidenceProblems(Map.of("5", "证据：StaffRule15DbTest#createSnapshotAfterEmailLock、CustomerNoClashTest#快照之后别人提交的撞号"), root))
        .isEmpty();
  }

  @Test
  @DisplayName("规则 15 不放宽：PLAIN_READ_OK 登记的普通读照样算（出金处理器夹具：审批中心 peek 已登记，之后加锁照报）")
  void 登记豁免不管规则15() throws IOException {
    Result r = LockOrder.analyze(PlainReadTest.fixture("good"), LockOrderTest.classpath(),
        PlainReadTest.reg(Map.of("archfixture.plainread.good.WithdrawalRepoOk#lockForUpdate", "出金单"), PlainReadTest.GOOD_OK));
    assertThat(r.plainReads()).as("规则 8～10 被登记放过").isEmpty();
    assertThat(r.snapFirst()).as("规则 15 照报").anyMatch(p -> Stream.of("CenterOk#peek", "规则15").allMatch(p::contains));
  }

  @Test
  @DisplayName("#5 误报证据②（crm-rule15-legacy#1）：生产代码写 team 表的只有 TeamRepo 建团队那一句（团队行只插不改，新建员工锁后读到的团队状态不会是旧的）；"
      + "以后加了改团队的语句这条就红，#5 要重判")
  void 误报5_团队行只插不改() throws IOException {
    List<TableOwnershipTest.Write> team = TableOwnershipTest.writes(TableOwnershipTest.mainSources(), java.util.Set.of("team")).stream()
        .filter(w -> w.table().equals("team")).toList();
    assertThat(team).singleElement().satisfies(w -> assertThat(w.where()).startsWith("admin/auth/TeamRepo.java:"));
  }
}
