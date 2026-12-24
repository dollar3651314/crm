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
 * 规则 18（{@link LockOrder#R_GAP_INSERT}）：同一事务里先对表 T 加锁读锁了间隙（WHERE 没有用等值条件覆盖主键 / 唯一键的全部列），之后又往 T 插行
 * （INSERT、INSERT IGNORE、ODKU、REPLACE、INSERT … SELECT），就报。"间隙锁 + 插入"第 3 次（#177 🔴2、#194 🔴1），按 C165 ③ 改成机器检查（#194 复审 🟡1）。
 * 上线时的存量冻结在 {@link GapInsertBaseline}（只减不增）。夹具在 {@code archfixture/gapinsert/}：bad（反例）、good（正例）、bypass（换写法绕过）；
 * 变异：把 #194 改好的入金回调 / 补单里"先插占位行"挪回加锁读之后，必须报。
 */
class GapInsertTest {
  static Result run(String dir) throws IOException {
    return LockOrder.analyze(fixture(dir), LockOrderTest.classpath(),
        new Registry(LockOrder.ORDER, Map.of(), Map.of(), Map.of(), LockOrder.SUBJECT_LOCKERS, Map.of()));
  }

  /** 夹具目录（archfixture/gapinsert/xxx）里的源码，键是相对 src/test/java 的路径 */
  static Map<String, String> fixture(String dir) throws IOException {
    Map<String, String> out = new TreeMap<>();
    Path root = PlainReadTest.FIXTURES.resolve("archfixture/gapinsert/" + dir);
    try (java.util.stream.Stream<Path> files = java.nio.file.Files.walk(root)) {
      for (Path f : files.filter(x -> x.toString().endsWith(".java")).toList()) {
        out.put(PlainReadTest.FIXTURES.relativize(f).toString().replace('\\', '/'), java.nio.file.Files.readString(f));
      }
    }
    return out;
  }

  /** 夹具里第一处含 marker 的"文件:行" */
  static String at(String dir, String file, String marker) throws IOException {
    String rel = "archfixture/gapinsert/" + dir + "/" + file;
    List<String> lines = java.nio.file.Files.readAllLines(PlainReadTest.FIXTURES.resolve(rel));
    for (int i = 0; i < lines.size(); i++) if (lines.get(i).contains(marker)) return rel + ":" + (i + 1);
    throw new AssertionError(rel + " 里没有 " + marker);
  }

  static Set<String> keys(Result r) {
    Set<String> out = new TreeSet<>();
    for (String m : r.gapInsert()) out.add(GapInsertBaseline.key(m));
    return out;
  }

  static String key(String dir, String lockCls, String lock, String insCls, String ins, String table) {
    String p = "archfixture.gapinsert." + dir + ".";
    return "规则18 | 锁 " + p + lockCls + "#" + lock + "（" + table + "）→ 插 " + p + insCls + "#" + ins;
  }

  @Test
  @DisplayName("crm-app 生产代码：加锁读锁了间隙之后不再插同一张表（规则 18；存量名单 GapInsertBaseline 只减不增）")
  void 生产代码() throws IOException {
    Result r = LockOrder.analyze(LockOrderTest.read(LockOrderTest.MAIN), LockOrderTest.classpath(), Registry.production());
    assertThat(GapInsertBaseline.problems(r.gapInsert(), GapInsertBaseline.ENTRIES)).as("规则 18：加锁读之后别再插同一张表（改法见每条报错）；存量名单只减不增").isEmpty();
    assertThat(r.lockSites()).as("至少扫到了现有的加锁读（路径没写错）").isGreaterThanOrEqualTo(50);
  }

  @Test
  @DisplayName("反例：范围加锁读后 INSERT / REPLACE / ODKU / INSERT…SELECT、主键范围、FORCE INDEX 唯一索引范围、唯一键只等值一部分列、经 repo 间接、循环里先插后锁，都报")
  void 反例() throws IOException {
    Result r = run("bad");
    assertThat(keys(r)).containsExactlyInAnyOrder(
        key("bad", "BadFx", "rangeThenInsert", "BadFx", "rangeThenInsert", "provider_callback"),
        key("bad", "BadFx", "replaceAfter", "BadFx", "replaceAfter", "provider_callback"),
        key("bad", "BadFx", "upsertAfter", "BadFx", "upsertAfter", "provider_callback"),
        key("bad", "BadFx", "insertSelectAfter", "BadFx", "insertSelectAfter", "provider_callback"),
        key("bad", "BadFx", "pkRange", "BadFx", "pkRange", "provider_callback"),
        key("bad", "BadFx", "forceUniqueRange", "BadFx", "forceUniqueRange", "fund_tx"),
        key("bad", "BadFx", "partialUnique", "BadFx", "partialUnique", "fund_tx"),
        key("bad", "RepoFx", "lockByCustomer", "RepoFx", "insert", "provider_callback"),
        key("bad", "BadFx", "loop", "BadFx", "loop", "provider_callback"));
    String range = r.gapInsert().stream().filter(m -> m.contains("rangeThenInsert")).findFirst().orElseThrow();
    assertThat(range).contains(LockOrder.R_GAP_INSERT, at("bad", "BadFx.java", "LOCK-RANGE"),
        at("bad", "BadFx.java", "INSERT-RANGE"), "改法");
  }

  @Test
  @DisplayName("正例：先插后锁（#194 写法）、主键等值、联合主键全部列等值、唯一键全部列等值、锁和插不同表、事务外 → 都不报")
  void 正例() throws IOException {
    Result r = run("good");
    assertThat(r.gapInsert()).isEmpty();
    assertThat(r.lockSites()).as("6 处加锁读都扫到了（另有插带客户外键的行算规则 17 的加锁点）").isGreaterThanOrEqualTo(6);
  }

  @Test
  @DisplayName("绕过：常量拼接、小写 / 反引号 / 库名 / INSERT IGNORE、主键等值但 OR 别的条件、主键和别的列比、IN 列表；"
      + "#196 审查：JOIN 里别的表的主键等值、FORCE INDEX(二级)+主键等值；复审 🟡A：FORCE/**/INDEX、USE INDEX、IGNORE INDEX(PRIMARY)；省略 INTO、修饰词、开头注释、REPLACE DELAYED → 都报")
  void 绕过() throws IOException {
    Result r = run("bypass");
    assertThat(keys(r)).containsExactlyInAnyOrder(
        key("bypass", "BypassFx", "constants", "BypassFx", "constants", "provider_callback"),
        key("bypass", "BypassFx", "spelling", "BypassFx", "spelling", "provider_callback"),
        key("bypass", "BypassFx", "orEq", "BypassFx", "orEq", "provider_callback"),
        key("bypass", "BypassFx", "eqColumn", "BypassFx", "eqColumn", "provider_callback"),
        key("bypass", "BypassFx", "inList", "BypassFx", "inList", "provider_callback"),
        key("bypass", "BypassFx", "joinOtherPk", "BypassFx", "joinOtherPk", "provider_callback"),
        key("bypass", "BypassFx", "forceSecondaryPkEq", "BypassFx", "forceSecondaryPkEq", "provider_callback"),
        key("bypass", "BypassFx", "forceCommentPkEq", "BypassFx", "forceCommentPkEq", "provider_callback"),
        key("bypass", "BypassFx", "useIndexPkEq", "BypassFx", "useIndexPkEq", "provider_callback"),
        key("bypass", "BypassFx", "ignorePrimaryPkEq", "BypassFx", "ignorePrimaryPkEq", "provider_callback"),
        key("bypass", "BypassFx", "noInto", "BypassFx", "noInto", "provider_callback"),
        key("bypass", "BypassFx", "modifiers", "BypassFx", "modifiers", "provider_callback"),
        key("bypass", "BypassFx", "leadingComment", "BypassFx", "leadingComment", "provider_callback"),
        key("bypass", "BypassFx", "replaceDelayed", "BypassFx", "replaceDelayed", "provider_callback"));
  }

  @Test
  @DisplayName("#196 审查 🟡5：规则 14 / 16 认写的表也去反引号（crm.`t` 认成 t）；规则 18 认插的表：省略 INTO、修饰词、开头注释")
  void 认表() {
    assertThat(LockOrder.writtenTable("UPDATE crm.`recon_diff` SET status = 'DONE' WHERE id = ?")).isEqualTo("recon_diff");
    assertThat(LockOrder.writtenTable("DELETE FROM crm.`recon_diff` WHERE id = ?")).isEqualTo("recon_diff");
    assertThat(LockOrder.upsertTable("INSERT INTO crm.`recon_diff` (id) VALUES (?) ON DUPLICATE KEY UPDATE id = id")).isEqualTo("recon_diff");
    assertThat(LockOrder.gapInsertTable("INSERT t (a) VALUES (?)")).isEqualTo("t");
    assertThat(LockOrder.gapInsertTable("INSERT HIGH_PRIORITY IGNORE t (a) VALUES (?)")).isEqualTo("t");
    assertThat(LockOrder.gapInsertTable("-- 说明\n INSERT INTO t (a) VALUES (?)")).isEqualTo("t");
    assertThat(LockOrder.gapInsertTable("REPLACE LOW_PRIORITY INTO t (a) VALUES (?)")).isEqualTo("t");
    assertThat(LockOrder.gapInsertTable("SELECT 'INSERT INTO t' FROM dual")).isNull();
  }

  static final Path MAKEUP = Path.of("app/crm/payment/deposit/DepositMakeupService.java");
  static final Path CALLBACK = Path.of("app/crm/payment/deposit/TopUpCallbackService.java");

  /** 把"先插占位行"挪到 bookedFund 加锁读之后（#194 审查 🔴1 改之前的顺序） */
  static String moveBooked(String src, String insertStart, String bookedLine) {
    assertThat(src).contains(insertStart, bookedLine);
    String noBooked = src.replace(bookedLine + "\n", "");
    return noBooked.replace(insertStart, bookedLine + "\n" + insertStart);
  }

  @Test
  @DisplayName("变异：补单、入金回调的占位插入挪回 bookedFund 加锁读之后 → 规则 18 报（锁 bookedFund（provider_callback）→ 插 insertCallback）")
  void 变异_占位插入挪到加锁读之后() throws IOException {
    Map<String, String> src = new TreeMap<>(LockOrderTest.read(LockOrderTest.MAIN));
    // 插行的 SQL 在 insertPending 调的 insertCallback 里
    String k = "规则18 | 锁 app.crm.payment.deposit.TopUpCallbackService#bookedFund（provider_callback）→ 插 app.crm.payment.deposit.TopUpCallbackService#insertCallback";
    Result base = LockOrder.analyze(src, LockOrderTest.classpath(), Registry.production());
    assertThat(keys(base)).doesNotContain(k);

    Map<String, String> m1 = new TreeMap<>(src);
    String mk = MAKEUP.toString().replace('\\', '/');
    m1.put(mk, moveBooked(m1.get(mk), "        long callbackId = callback.insertPending(",
        "        Long prior = TopUpCallbackService.bookedFund(jdbc, customerId, it.chain(), it.txid());"));
    Result r1 = LockOrder.analyze(m1, LockOrderTest.classpath(), Registry.production());
    assertThat(r1.gapInsert()).as("补单变异").anyMatch(x -> x.contains(k) && x.contains("入口 app.crm.payment.deposit.DepositMakeupService"));

    Map<String, String> m2 = new TreeMap<>(src);
    String cb = CALLBACK.toString().replace('\\', '/');
    m2.put(cb, moveBooked(m2.get(cb), "        long callbackId = insertPending(eventId, type,",
        "        Long prior = bookedFund(jdbc, customer.id(), crmChain, txid);"));
    Result r2 = LockOrder.analyze(m2, LockOrderTest.classpath(), Registry.production());
    assertThat(r2.gapInsert()).as("入金回调变异").anyMatch(x -> x.contains(k) && x.contains("入口 app.crm.payment.deposit.TopUpCallbackService#handle"));
  }

  static final String K1 = "规则18 | 锁 archfixture.gapinsert.bad.BadFx#rangeThenInsert（provider_callback）→ 插 archfixture.gapinsert.bad.BadFx#rangeThenInsert";

  @Test
  @DisplayName("存量名单：逐条完全相等才算；新增命中报红、不再命中报红、分类写错报红")
  void 存量名单() throws IOException {
    List<String> one = run("bad").gapInsert().stream().filter(x -> x.contains("BadFx#rangeThenInsert")).toList();
    assertThat(one).hasSize(1);
    assertThat(GapInsertBaseline.problems(one, Map.of(K1, "#1 真问题"))).isEmpty();
    assertThat(GapInsertBaseline.problems(one, Map.of())).singleElement().asString().contains("新增命中");
    // 键要完全相等：少一截（前缀）、只写方法名都不算
    assertThat(GapInsertBaseline.problems(one, Map.of(K1.substring(0, K1.length() - 1), "#1 真问题"))).hasSize(2);
    String gone = "规则18 | 锁 archfixture.Gone#lock（t）→ 插 archfixture.Gone#insert";
    assertThat(GapInsertBaseline.problems(one, Map.of(K1, "#1 真问题", gone, "#2 待定"))).singleElement().asString().contains(gone, "不再命中");
    assertThat(GapInsertBaseline.problems(one, Map.of(K1, "以后再说"))).singleElement().asString().contains("以后再说");
    assertThat(GapInsertBaseline.problems(one, Map.of(K1, "#1 误报"))).as("规则 18 没有误报分类").hasSize(1);
  }

  @Test
  @DisplayName("存量名单范围：不超过冻结时的 16 条，键只能是冻结时那 16 个里的（修掉一条不能换新键顶上，#196 审查 🟡6），分类齐全")
  void 存量范围() {
    assertThat(GapInsertBaseline.FROZEN).isEqualTo(16);
    assertThat(GapInsertBaseline.FROZEN_KEYS).hasSize(GapInsertBaseline.FROZEN);
    assertThat(GapInsertBaseline.FROZEN_KEYS).containsAll(GapInsertBaseline.ENTRIES.keySet());
    assertThat(GapInsertBaseline.ENTRIES).hasSizeLessThanOrEqualTo(GapInsertBaseline.FROZEN);
    assertThat(GapInsertBaseline.ENTRIES.values()).allMatch(v -> GapInsertBaseline.KIND.matcher(v).matches());
  }

  @Test
  @DisplayName("主键 / 唯一键从迁移解析：几张关键表的键对得上（和库的完整核对在 FkCustomerListDbTest）")
  void 迁移解析() {
    Map<String, Map<String, List<String>>> k = LockOrder.uniqueKeys();
    assertThat(k.get("provider_callback")).containsEntry("PRIMARY", List.of("id"));
    assertThat(k.get("deposit_address")).containsEntry("PRIMARY", List.of("customer_id", "chain"));
    assertThat(k.get("fund_tx")).containsEntry("uk_fund_tx_provider_event", List.of("provider", "provider_event_id"));
    assertThat(k.get("recon_diff")).containsKey("uk_recon_diff_open_login");
    assertThat(k.get("ib_node")).containsKey("uk_ib_node_invite");
  }
}
