package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.arch.LockOrder.Registry;
import app.crm.arch.LockOrder.Result;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 规则 19（{@link LockOrder#R_GATE_FIRST}）：事务里对 review_scope、ib_plan_binding、chain_quota_version、account_attr_log 做会锁间隙的加锁读或改行
 * （WHERE 没有用等值条件覆盖主键 / 唯一键的全部列），之前本事务必须已经锁了闸门行 review_scope_gate。crm-gap-insert-legacy#3（主会话定 ④）：
 * 规则 18 存量 #5、#13 实测会死锁，按"补拿闸门行"修，之后用这条机器检查守住；豁免登记在 {@link GateFirstExempt}，上线时为空。
 * 夹具在 {@code archfixture/gatefirst/}：bad（反例）、good（正例）、bypass（换写法绕过）；变异：去掉某个入口的闸门 → 报。
 * <p>拦不了（静态检查不分支）：闸门拿在 if 的一个分支里、另一个分支没拿，本检查当成都拿了（IbApplyHandler 以前"选了上级才 probe"就是这样漏的）；
 * 这种靠真并发用例（rebate/GateFirstDbTest）兜。
 */
class GateFirstTest {
  static Result run(String dir) throws IOException {
    return LockOrder.analyze(fixture(dir), LockOrderTest.classpath(),
        new Registry(LockOrder.ORDER, Map.of(), Map.of(), Map.of(), LockOrder.SUBJECT_LOCKERS, Map.of()));
  }

  static Map<String, String> fixture(String dir) throws IOException {
    Map<String, String> out = new TreeMap<>();
    Path root = PlainReadTest.FIXTURES.resolve("archfixture/gatefirst/" + dir);
    try (java.util.stream.Stream<Path> files = java.nio.file.Files.walk(root)) {
      for (Path f : files.filter(x -> x.toString().endsWith(".java")).toList()) {
        out.put(PlainReadTest.FIXTURES.relativize(f).toString().replace('\\', '/'), java.nio.file.Files.readString(f));
      }
    }
    return out;
  }

  static Set<String> keys(Result r) {
    Set<String> out = new TreeSet<>();
    for (String m : r.gateFirst()) out.add(GateFirstExempt.key(m));
    return out;
  }

  static String key(String dir, String entryCls, String entry, String what, String cls, String method, String table) {
    String p = "archfixture.gatefirst." + dir + ".";
    return "规则19 | 入口 " + p + entryCls + "#" + entry + " → " + what + " " + p + cls + "#" + method + "（" + table + "）";
  }

  @Test
  @DisplayName("crm-app 生产代码：碰在审登记 / 方案绑定段 / 链路额度版本 / 账号归属段的间隙之前都拿了闸门行（规则 19；豁免登记 GateFirstExempt 为空）")
  void 生产代码() throws IOException {
    Result r = LockOrder.analyze(LockOrderTest.read(LockOrderTest.MAIN), LockOrderTest.classpath(), Registry.production());
    assertThat(GateFirstExempt.problems(r.gateFirst(), GateFirstExempt.ENTRIES)).as("规则 19：先拿闸门行（改法见每条报错）").isEmpty();
    assertThat(GateFirstExempt.ENTRIES).as("上线时豁免登记为空；要加先报主会话").isEmpty();
    assertThat(r.lockSites()).as("至少扫到了现有的加锁读（路径没写错）").isGreaterThanOrEqualTo(50);
  }

  @Test
  @DisplayName("反例：在审登记 / 方案绑定段 / 链路额度版本（唯一键只等值一部分列）加锁读、释放在审登记、改归属段、删登记、先锁后拿闸门、经 repo 间接，都报；"
      + "处理器两个实现、只有一个拿闸门：没拿的那个照报、拿了的不报（另一个实现里拿的闸门不算）；"
      + "闸门行 FOR SHARE、锁不存在的 id、占位符 id、SKIP LOCKED、REQUIRES_NEW 内层拿的不算拿了闸门；INSERT … SELECT 读这几张表算锁间隙")
  void 反例() throws IOException {
    Result r = run("bad");
    assertThat(keys(r)).containsExactlyInAnyOrder(
        key("bad", "BadFx", "scopeRange", "加锁读", "BadFx", "scopeRange", "review_scope"),
        key("bad", "BadFx", "release", "改行", "BadFx", "release", "review_scope"),
        key("bad", "BadFx", "bindingRange", "加锁读", "BadFx", "bindingRange", "ib_plan_binding"),
        key("bad", "BadFx", "versionPartial", "加锁读", "BadFx", "versionPartial", "chain_quota_version"),
        key("bad", "BadFx", "attrUpdate", "改行", "BadFx", "attrUpdate", "account_attr_log"),
        key("bad", "BadFx", "scopeDelete", "改行", "BadFx", "scopeDelete", "review_scope"),
        key("bad", "BadFx", "gateAfter", "加锁读", "BadFx", "gateAfter", "account_attr_log"),
        key("bad", "BadFx", "viaRepo", "加锁读", "RepoFx", "lockSegments", "account_attr_log"),
        key("bad", "CenterFx", "approve", "改行", "BareHandler", "apply", "review_scope"),
        // #203 审查 🟡1（审查写法 X1 FOR SHARE、X2 REQUIRES_NEW 内层、X4 id = 2、X5 INSERT … SELECT，另加占位符、SKIP LOCKED）：只有 review_scope_gate 主键等值 id = 1 的 FOR UPDATE（不带 SKIP LOCKED）、在本层事务里拿的才算拿了闸门
        key("bad", "WeakGateFx", "sharedGate", "加锁读", "WeakGateFx", "sharedGate", "review_scope"),
        key("bad", "WeakGateFx", "missingGate", "改行", "WeakGateFx", "missingGate", "account_attr_log"),
        key("bad", "WeakGateFx", "paramGate", "加锁读", "WeakGateFx", "paramGate", "ib_plan_binding"),
        key("bad", "WeakGateFx", "skipGate", "改行", "WeakGateFx", "skipGate", "review_scope"),
        key("bad", "WeakGateFx", "innerGate", "改行", "WeakGateFx", "innerGate", "account_attr_log"),
        key("bad", "WeakGateFx", "insertSelect", "插入时读", "WeakGateFx", "insertSelect", "account_attr_log"));
    String range = r.gateFirst().stream().filter(m -> m.contains("BadFx#scopeRange")).findFirst().orElseThrow();
    assertThat(range).contains(LockOrder.R_GATE_FIRST, "archfixture/gatefirst/bad/BadFx.java:" + line("bad", "BadFx.java", "SCOPE-RANGE"), "改法");
    String rel = r.gateFirst().stream().filter(m -> m.contains("BadFx#release")).findFirst().orElseThrow();
    assertThat(rel).contains("archfixture/gatefirst/bad/BadFx.java:" + line("bad", "BadFx.java", "RELEASE"));
  }

  static int line(String dir, String file, String marker) throws IOException {
    List<String> lines = java.nio.file.Files.readAllLines(PlainReadTest.FIXTURES.resolve("archfixture/gatefirst/" + dir + "/" + file));
    for (int i = 0; i < lines.size(); i++) if (lines.get(i).contains(marker)) return i + 1;
    throw new AssertionError(file + " 里没有 " + marker);
  }

  @Test
  @DisplayName("正例：先拿闸门（经别的方法）再锁间隙 / 改行、主键等值的锁读 / 改行 / 删行、唯一键全部列等值、别的表、事务外、"
      + "REQUIRES_NEW 内层自己先拿闸门（反引号写法）、INSERT … SELECT 先拿闸门或按主键读 → 都不报")
  void 正例() throws IOException {
    Result r = run("good");
    assertThat(r.gateFirst()).isEmpty();
    assertThat(r.lockSites()).as("夹具里的加锁读都扫到了").isGreaterThanOrEqualTo(5);
  }

  @Test
  @DisplayName("绕过：常量拼接、小写 / 反引号 / 库名、主键等值但 OR 别的条件、主键 IN 列表、多表 UPDATE、主键等值带索引提示、REPLACE → 都报")
  void 绕过() throws IOException {
    Result r = run("bypass");
    assertThat(keys(r)).containsExactlyInAnyOrder(
        key("bypass", "BypassFx", "constants", "改行", "BypassFx", "constants", "account_attr_log"),
        key("bypass", "BypassFx", "lowerQuoted", "改行", "BypassFx", "lowerQuoted", "review_scope"),
        key("bypass", "BypassFx", "pkOr", "改行", "BypassFx", "pkOr", "account_attr_log"),
        key("bypass", "BypassFx", "pkIn", "改行", "BypassFx", "pkIn", "ib_plan_binding"),
        key("bypass", "BypassFx", "joinUpdate", "改行", "BypassFx", "joinUpdate", "review_scope"),
        key("bypass", "BypassFx", "hinted", "加锁读", "BypassFx", "hinted", "account_attr_log"),
        key("bypass", "BypassFx", "replace", "改行", "BypassFx", "replace", "account_attr_log"));
  }

  @Test
  @DisplayName("豁免登记：逐条完全相等才算；没登记的命中报红、不再命中报红、没写原因报红")
  void 豁免登记() throws IOException {
    List<String> one = run("bad").gateFirst().stream().filter(x -> x.contains("BadFx#attrUpdate")).toList();
    assertThat(one).hasSize(1);
    String k = key("bad", "BadFx", "attrUpdate", "改行", "BadFx", "attrUpdate", "account_attr_log");
    assertThat(GateFirstExempt.problems(one, Map.of(k, "单句自动提交"))).isEmpty();
    assertThat(GateFirstExempt.problems(one, Map.of())).singleElement().asString().contains("规则 19 命中");
    assertThat(GateFirstExempt.problems(one, Map.of(k.substring(0, k.length() - 1), "x"))).as("键少一截不算").hasSize(2);
    String gone = "规则19 | 入口 archfixture.Gone#x → 改行 archfixture.Gone#y（review_scope）";
    assertThat(GateFirstExempt.problems(one, Map.of(k, "x", gone, "y"))).singleElement().asString().contains(gone, "不再命中");
    assertThat(GateFirstExempt.problems(one, Map.of(k, " "))).singleElement().asString().contains("没写原因");
  }

  static final String OWNER = "app/crm/customer/internal/MtOwnerApprovalHandler.java";
  static final String SCOPES = "app/crm/ib/internal/ReviewScopeService.java";

  /** src 里唯一一处 from 换成 to */
  static Map<String, String> mutate(Map<String, String> src, String file, String from, String to) {
    Map<String, String> m = new TreeMap<>(src);
    String s = m.get(file);
    assertThat(s).as(file).isNotNull();
    assertThat(s.indexOf(from)).as("%s 里有 %s", file, from).isNotNegative();
    assertThat(s.indexOf(from, s.indexOf(from) + 1)).as("%s 里 %s 只有一处", file, from).isNegative();
    m.put(file, s.replace(from, to));
    return m;
  }

  @Test
  @DisplayName("变异：去掉账号归属变更 lockSubject 里的闸门 → 报（审批通过改归属段）；去掉在审登记 lock / register / probe 里的闸门 → 报（复核、发起、IB 申请通过）")
  void 变异_去掉闸门() throws IOException {
    Map<String, String> src = LockOrderTest.read(LockOrderTest.MAIN);
    Result base = LockOrder.analyze(src, LockOrderTest.classpath(), Registry.production());
    assertThat(base.gateFirst()).isEmpty();

    Result owner = LockOrder.analyze(mutate(src, OWNER, "    gate.enter();\n", ""), LockOrderTest.classpath(), Registry.production());
    assertThat(keys(owner)).as("归属变更不拿闸门：审批通过（ApprovalAdminService / ApprovalCenter 入口）改归属段")
        .anyMatch(k -> k.endsWith("→ 改行 app.crm.ib.internal.AccountAttrService#reassign（account_attr_log）"));

    String lockBody = "      Map<Long, Long> parents = tree.lockNodes(order.type(), order.no());\n      gate();\n";
    Result lock = LockOrder.analyze(mutate(src, SCOPES, lockBody, lockBody.replace("      gate();\n", "")), LockOrderTest.classpath(), Registry.production());
    assertThat(keys(lock)).as("复核 lock 不拿闸门（IB 换上级、返佣复核的 lockSubject）").anyMatch(k -> k.endsWith("加锁读 app.crm.ib.internal.ReviewScopeService#lock（review_scope）"));

    String reg = "      lockTree(scope.ibIds());\n      gate();\n      Optional<Conflict> c = firstConflict(kind, scope);";
    Result register = LockOrder.analyze(mutate(src, SCOPES, reg, reg.replace("      gate();\n", "")), LockOrderTest.classpath(), Registry.production());
    assertThat(keys(register)).as("发起 register 不拿闸门").anyMatch(k -> k.contains("ReviewScopeService#overlapping（review_scope）"));

    String probe = "      lockTree(scope.ibIds());\n      gate();\n      return firstConflict(kind, scope);";
    Result pr = LockOrder.analyze(mutate(src, SCOPES, probe, probe.replace("      gate();\n", "")), LockOrderTest.classpath(), Registry.production());
    assertThat(keys(pr)).as("IB 申请通过 probe 不拿闸门（IbApplyHandler 的 enter 排在 probe 之后，probe 里的加锁读就先碰了间隙）")
        .anyMatch(k -> k.contains("ReviewScopeService#overlapping（review_scope）"));
  }
}
