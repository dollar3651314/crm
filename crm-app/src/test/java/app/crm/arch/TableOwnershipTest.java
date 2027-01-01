package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;

/**
 * 表归属检查（第 2 批 PR-③ 第 2 轮 🟡11）：每张表归一个模块，<b>只有归属模块的正式代码能写它</b>（INSERT / REPLACE / UPDATE / DELETE）；
 * 别的模块要改，经归属模块的 api 调用。已有的例外逐条列在 {@link #EXCEPTIONS}（带原因，和项目地图第 4 节"模块边界的例外"同一张表），
 * 新加跨模块写会被拦；例外不再用了也报（免得名单只增不减）。迁移里新建的表要先在 {@link #OWNER} 登记归属。
 * <p>怎么认（不用正则，ParserFirstTest）：用 JDK 的 Java 解析器读 {@code src/main/java}，取出每个字符串字面量和"字符串相加"的整串
 * （中间的变量当成 {@code ?}），按空白切成词，找 {@code INSERT [IGNORE] INTO 表}、{@code REPLACE INTO 表}、{@code DELETE FROM 表}、
 * {@code UPDATE 表}（前一个词是 KEY / FOR 的不算：{@code ON DUPLICATE KEY UPDATE}、{@code FOR UPDATE}）；只认迁移里建过的表名。
 * 仓库的 SQL 一律大写关键字、写在 Java 字符串里。只读（SELECT、加锁读）不管：跨模块读由模块边界检查和审查管。
 * <p>拦不住的：表名本身用变量拼（{@code "UPDATE " + table}）；SQL 不在 Java 字符串里（读文件）；小写关键字。
 */
class TableOwnershipTest {
  static final Path MAIN = Path.of("src/main/java/app/crm");
  static final Path MIGRATIONS = Path.of("src/main/resources/db/migration");

  /** 表 → 归属模块（common 也算一个："公共"表由 common 里的唯一入口写） */
  static final Map<String, String> OWNER = Map.ofEntries(
      Map.entry("alert_recipient", "alert"),
      Map.entry("admin_ip_allow", "admin"), Map.entry("admin_login_ticket", "admin"), Map.entry("admin_session", "admin"), Map.entry("login_log", "admin"),
      Map.entry("permission", "admin"), Map.entry("role", "admin"), Map.entry("role_permission", "admin"), Map.entry("staff", "admin"),
      Map.entry("staff_email_code", "admin"), Map.entry("staff_invite", "admin"),
      // 第 5 批我方先给第 7 项（V43）：团队、员工团队段
      Map.entry("team", "admin"), Map.entry("staff_team_log", "admin"),
      Map.entry("approval", "approval"), Map.entry("approval_step", "approval"), Map.entry("approval_suspend", "approval"), Map.entry("approval_type", "approval"), Map.entry("approval_day_total", "approval"),
      Map.entry("audit_log", "common"), Map.entry("doc_seq", "common"),
      Map.entry("customer", "customer"), Map.entry("customer_notice", "customer"),
      Map.entry("customer_follow_up", "customer"), Map.entry("customer_note", "customer"), Map.entry("customer_handover", "customer"), Map.entry("customer_tag", "customer"),
      Map.entry("customer_tag_link", "customer"),
      // 待 Amos 裁决：ib_account_owner、ib_owner_request 是否挪到 ib 模块（外包写在 customer 的 IbPromoService 里，先按现状登记）
      Map.entry("ib_account_owner", "customer"), Map.entry("ib_owner_request", "customer"),
      Map.entry("customer_agreement", "kyc"), Map.entry("customer_email_code", "identity"), Map.entry("customer_login_log", "identity"),
      Map.entry("customer_session", "identity"),
      Map.entry("ib_node", "ib"), Map.entry("promo_link", "ib"),
      Map.entry("kyc_application", "kyc"), Map.entry("kyc_doc", "kyc"), Map.entry("kyc_doc_use", "kyc"), Map.entry("kyc_reject_item", "kyc"),
      Map.entry("mail_outbox", "notify"), Map.entry("notice_read", "notify"), Map.entry("notify_template", "notify"), Map.entry("staff_notice", "notify"),
      Map.entry("sales_assignment_log", "sales"),
      Map.entry("mt_account", "mtsync"), Map.entry("mt_alert", "mtsync"), Map.entry("mt_change", "mtsync"), Map.entry("mt_group", "mtsync"),
      Map.entry("mt_symbol", "mtsync"), Map.entry("mt_sync_run", "mtsync"), Map.entry("mt_sync_baseline", "mtsync"),
      Map.entry("mt_account_type", "tradeacct"), Map.entry("mt_leverage_order", "tradeacct"), Map.entry("mt_login_pool", "tradeacct"), Map.entry("mt_open_order", "tradeacct"),
      Map.entry("sys_param", "common"),
      Map.entry("wallet", "funds"), Map.entry("wallet_ledger", "funds"),
      // 第 3 批 B3-1 / B3-2 登记：入金地址归 payment（DepositAddressService），资金单归 funds（FundTxService）
      Map.entry("deposit_address", "payment"), Map.entry("fund_tx", "funds"), Map.entry("withdraw_address_block", "funds"),
      // 资金第 4 条（crm-batch-b#1，V81）：MT5 同单号多笔选一笔记完成的待复核记录归 funds（TransferDupPickService 唯一写入口）
      Map.entry("transfer_dup_pick", "funds"),
      // 第 3 批 B3-3 登记（V24）：回调记录归 payment（技术方案 1.4"payment = 支付接口层"、5.7 / 5.8 每次回调记一行）；
      // 业绩事件归 sales（1.4"sales 管分配段、业绩事件、业绩日快照"、7.7）。别的模块写 perf_event（回调入账、以后返佣引擎）经 sales 的 api，不加例外
      Map.entry("provider_callback", "payment"), Map.entry("perf_event", "sales"), Map.entry("perf_daily", "sales"),
      // 第 3 批 B3-4 登记（V25）：对账差异归 recon（1.4"recon 管对账批次、差异、调账"、7.3 / 7.4）。补漏扫描、冲正回调在 payment，
      // 写差异经 recon.api.ReconDiffs，不加 payment → recon_diff 例外；标已冲正经 FundTxService.markReversed、清 FTD 经 Customers.clearFirstDeposit
      Map.entry("recon_diff", "recon"),
      // 第 4 批派工前登记（表名照第 4 批任务书（四）B4-2、（六）B4-6 写死的；归属按技术方案 1.4"risk 管限制出金""funds 管资金单"）：
      // 风控限制归 risk（B4-2，17.5）；待付款阶段的出金挂起原因归 funds（B4-6，技术方案 5.5 续 payout_suspend，只经 suspend.add / remove 写）
      Map.entry("restriction", "risk"), Map.entry("payout_suspend", "funds"),
      // 第 5 批派工前（我方先给，Q2 A，V34）：时钟取样归 common（生效时刻函数 EffectiveTime 读、ClockSamples 是唯一写入口；取样的定时任务在 mtsync，经 common 写）
      Map.entry("clock_sample", "common"),
      // 第 6 批 B6-7（V50）：监控计数归 common（记数的地方分在 payment、统一错误处理，判阈值的在 monitor；唯一写入口 common.monitor.MonitorCounts）
      Map.entry("monitor_count", "common"),
      // 第 7 批 B7-6（V59）：证件密钥校验样本归 common（唯一写入口 common.crypto.DocKeyCheck，启动时补样本）
      Map.entry("doc_key_check", "common"),
      // 第 5 批 B5-1 派工前登记（表名照第 5 批任务书（三）B5-1 写死的；归属照任务书（二）第二节：方案、版本、链路额度、方案绑定段归 rebate，
      // 在审登记、IB 上级段归 ib）
      Map.entry("rebate_plan", "rebate"), Map.entry("plan_version", "rebate"), Map.entry("plan_rule", "rebate"),
      Map.entry("chain_quota_version", "rebate"), Map.entry("chain_quota_member", "rebate"), Map.entry("chain_quota", "rebate"),
      Map.entry("ib_plan_binding", "rebate"), Map.entry("review_scope", "ib"), Map.entry("review_scope_gate", "ib"), Map.entry("ib_parent_log", "ib"), Map.entry("ib_application", "ib"), Map.entry("ib_move_order", "ib"),
      // 第 5 批 B5-2（V38；归属照任务书（二）第二节）：成交副本、游标、任务租约、明细、统计、日闸归 rebate；账号归属段归 ib（Q3 A，开户、改归属单经
      // ib.api.AccountAttrs 写，ib_account_owner 停写）；组变更段归 mtsync（本块只在迁移里回填第一段，新写入在 B5-5）
      Map.entry("deal_copy", "rebate"), Map.entry("deal_calc", "rebate"), Map.entry("pull_cursor", "rebate"), Map.entry("job_lease", "rebate"), Map.entry("commission_item", "rebate"),
      Map.entry("commission_agg_daily", "rebate"), Map.entry("day_gate", "rebate"), Map.entry("account_attr_log", "ib"), Map.entry("account_group_log", "mtsync"),
      // 第 5 批 B5-3（V39；归属照任务书（二）第二节"日结单、整天补拉记录归 rebate"）：日结单、整天补拉见到的成交、日结任务记录
      Map.entry("settlement", "rebate"), Map.entry("refill_seen", "rebate"), Map.entry("settle_run", "rebate"),
      // 第 5 批 B5-4（V40；#96 审查 🔴）：提佣核对快照
      Map.entry("cwd_review", "rebate"),
      // 第 5 批 B5-5（V41）：夏令时结束那一小时的整小时查询读数（10.4 第 5 条），算佣拉成交时写、判"确定第二遍"时读
      Map.entry("dst_hour_query", "rebate"),
      // 第 6 批 B6-1 夜间任务链（V46）；B241 业绩日快照水位归 sales
      // 第 7 批 B7-1 登记（V55）：恢复数据状态归 restore（只由服务器命令写 pending，应用里只读和记转换时刻）
      Map.entry("restore_state", "restore"),
      Map.entry("restore_confirm_log", "restore"), // 第 7 批 B7-4
      Map.entry("restore_payout_check", "funds"),
      Map.entry("restore_orphan_import", "recon"),
      Map.entry("nightly_day", "nightly"), Map.entry("nightly_run", "nightly"), Map.entry("nightly_alert", "nightly"), Map.entry("perf_daily_mark", "sales"),
      // 第 6 批 B6-2 对账批次（V47）
      Map.entry("recon_batch", "recon"));

  /** 允许的跨模块写（"写的模块 -> 表"）和原因。改这里要同时改项目地图第 4 节"模块边界的例外" */
  static final Map<String, String> EXCEPTIONS = Map.of(
      "identity -> customer", "登录失败计数、锁定、改密码（LoginFailures、PortalAuthService.resetPassword）：和登录在同一事务里，第 2 批先不拆",
      "kyc -> customer", "KYC 通过 / 撤销 / 重置驳回次数改 status、kyc_verified_at、kyc_locked：和认证单在同一事务、同一把客户行锁里",
      "sales -> customer", "分配销售改 sales_id（SalesRepo）：和分配日志同一事务",
      "identity -> customer_notice", "IB 收到新客户的站内信（PortalAuthService.notifyIb）：customer 模块还没有站内信的 api",
      "kyc -> customer_notice", "KYC 结果的站内信（KycService）：customer 模块还没有站内信的 api",
      "tradeacct -> mt_account", "改杠杆成功时更新账号快照的杠杆（MtLeverageService.finish）：和单据改 DONE 同一事务；mtsync 还没有改快照的 api");

  /** 一处写表："模块 -> 表" 和位置 */
  record Write(String module, String table, String where) {
    String key() {
      return module + " -> " + table;
    }
  }

  /** 按空白切词（不用正则） */
  static List<String> words(String s) {
    List<String> out = new ArrayList<>();
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (Character.isWhitespace(c)) {
        if (!b.isEmpty()) out.add(b.toString());
        b.setLength(0);
      } else b.append(c);
    }
    if (!b.isEmpty()) out.add(b.toString());
    return out;
  }

  /** 表名那个词：去掉反引号，截到 "(" 或 "," 为止 */
  static String tableWord(String w) {
    String t = w.replace("`", "");
    for (char stop : new char[] {'(', ',', ';'}) {
      int i = t.indexOf(stop);
      if (i >= 0) t = t.substring(0, i);
    }
    return t;
  }

  /** 一段 SQL 文字里写了哪些表（按出现顺序） */
  static List<String> writtenTables(String sql) {
    List<String> w = words(sql);
    List<String> out = new ArrayList<>();
    for (int i = 0; i < w.size(); i++) {
      String k = w.get(i);
      int at = -1;
      if (k.equals("INSERT")) {
        int j = i + 1;
        if (j < w.size() && w.get(j).equals("IGNORE")) j++;
        if (j < w.size() && w.get(j).equals("INTO")) at = j + 1;
      } else if ((k.equals("REPLACE") || k.equals("DELETE")) && i + 1 < w.size() && w.get(i + 1).equals(k.equals("REPLACE") ? "INTO" : "FROM")) {
        at = i + 2;
      } else if (k.equals("UPDATE") && !(i > 0 && (w.get(i - 1).equals("KEY") || w.get(i - 1).equals("FOR")))) {
        at = i + 1;
      }
      if (at > 0 && at < w.size()) out.add(tableWord(w.get(at)));
    }
    return out;
  }

  /** 读 Java 源码（文件名 → 源码），取出字符串和字符串相加的整串，找写表语句；只认 tables 里的名字 */
  static List<Write> writes(Map<String, String> sources, Set<String> tables) {
    return writes(sources, tables, TableOwnershipTest::writtenTables);
  }

  /** 同上，"一段 SQL 文字里写了哪些表"换成 finder（例如 CreateBothCallersTest 只认插入） */
  static List<Write> writes(Map<String, String> sources, Set<String> tables, java.util.function.Function<String, List<String>> finder) {
    JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
    List<JavaFileObject> objs = new ArrayList<>();
    sources.forEach((name, src) -> objs.add(new SimpleJavaFileObject(URI.create("string:///" + name), JavaFileObject.Kind.SOURCE) {
      @Override
      public CharSequence getCharContent(boolean ignoreEncodingErrors) {
        return src;
      }
    }));
    JavacTask task = (JavacTask) jc.getTask(null, null, d -> {}, List.of("-proc:none"), null, objs);
    SourcePositions pos = Trees.instance(task).getSourcePositions();
    List<Write> out = new ArrayList<>();
    try {
      for (CompilationUnitTree u : task.parse()) {
        String file = u.getSourceFile().toUri().getPath().substring(1);
        String module = file.contains("/") ? file.substring(0, file.indexOf('/')) : "";
        new TreeScanner<Void, Void>() {
          void record(Tree t, String text) {
            long line = u.getLineMap().getLineNumber(pos.getStartPosition(u, t));
            for (String table : finder.apply(text)) if (tables.contains(table)) out.add(new Write(module, table, file + ":" + line));
          }

          /** 字符串相加：整串拼起来（变量当 ?）；里面不是字符串的部分（方法调用的参数）照常往下找 */
          @Override
          public Void visitBinary(BinaryTree b, Void v) {
            if (b.getKind() == Tree.Kind.PLUS && hasString(b)) {
              StringBuilder sb = new StringBuilder();
              List<ExpressionTree> others = new ArrayList<>();
              flatten(b, sb, others);
              record(b, sb.toString());
              for (ExpressionTree o : others) scan(o, null);
              return null;
            }
            return super.visitBinary(b, v);
          }

          @Override
          public Void visitLiteral(LiteralTree l, Void v) {
            if (l.getValue() instanceof String s) record(l, s);
            return null;
          }
        }.scan(u, null);
      }
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    return out;
  }

  static boolean hasString(ExpressionTree e) {
    if (e instanceof LiteralTree l) return l.getValue() instanceof String;
    if (e instanceof BinaryTree b && b.getKind() == Tree.Kind.PLUS) return hasString(b.getLeftOperand()) || hasString(b.getRightOperand());
    return false;
  }

  static void flatten(ExpressionTree e, StringBuilder sb, List<ExpressionTree> others) {
    if (e instanceof BinaryTree b && b.getKind() == Tree.Kind.PLUS) {
      flatten(b.getLeftOperand(), sb, others);
      flatten(b.getRightOperand(), sb, others);
    } else if (e instanceof LiteralTree l && l.getValue() instanceof String s) {
      sb.append(s);
    } else {
      sb.append(" ? ");
      others.add(e);
    }
  }

  /** 问题清单：没登记归属的表、跨模块写（不在例外里）、不再用的例外 */
  static List<String> problems(Set<String> tables, List<Write> all) {
    List<String> p = new ArrayList<>();
    for (String t : new TreeSet<>(tables)) if (!OWNER.containsKey(t)) p.add("表 " + t + " 没登记归属模块（TableOwnershipTest.OWNER）");
    Set<String> used = new TreeSet<>();
    for (Write w : all) {
      String owner = OWNER.get(w.table());
      if (owner == null || owner.equals(w.module())) continue;
      if (EXCEPTIONS.containsKey(w.key())) {
        used.add(w.key());
        continue;
      }
      p.add(w.where() + "：" + w.module() + " 模块写了 " + owner + " 模块的表 " + w.table() + "（经 " + owner + " 的 api 调用，或在例外名单里写明原因）");
    }
    for (String e : new TreeSet<>(EXCEPTIONS.keySet())) if (!used.contains(e)) p.add("例外 " + e + " 已经用不到了，从名单里删掉");
    return p;
  }

  /** 迁移里 CREATE TABLE 的表名 */
  static Set<String> tables() throws IOException {
    Set<String> t = new TreeSet<>();
    try (Stream<Path> s = Files.walk(MIGRATIONS)) {
      for (Path f : s.filter(x -> x.toString().endsWith(".sql")).toList()) {
        List<String> w = words(Files.readString(f, StandardCharsets.UTF_8));
        for (int i = 0; i + 2 < w.size(); i++) {
          if (!w.get(i).toUpperCase(Locale.ROOT).equals("CREATE") || !w.get(i + 1).toUpperCase(Locale.ROOT).equals("TABLE")) continue;
          int j = i + 2;
          if (w.get(j).equalsIgnoreCase("IF") && j + 3 < w.size()) j += 3;
          String name = tableWord(w.get(j));
          // 注释里的"CREATE TABLE …"说明文字不算：表名只能是小写字母、数字、下划线
          if (!name.isEmpty() && name.chars().allMatch(c -> (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_')) t.add(name);
        }
      }
    }
    return t;
  }

  static Map<String, String> mainSources() throws IOException {
    Map<String, String> src = new TreeMap<>();
    try (Stream<Path> s = Files.walk(MAIN)) {
      for (Path f : s.filter(x -> x.toString().endsWith(".java")).toList()) {
        src.put(MAIN.relativize(f).toString().replace('\\', '/'), Files.readString(f, StandardCharsets.UTF_8));
      }
    }
    return src;
  }

  @Test
  void 只有归属模块能写自己的表_例外逐条列明() throws IOException {
    Set<String> tables = tables();
    assertThat(tables).as("迁移里读不到表，检查本身坏了").contains("customer", "kyc_application", "audit_log", "promo_link");
    List<Write> all = writes(mainSources(), tables);
    assertThat(all).as("一处写表语句都没找到，检查本身坏了").hasSizeGreaterThan(30);
    assertThat(all).as("多行拼起来的 INSERT 也认得出").anySatisfy(w -> assertThat(w.key()).isEqualTo("kyc -> kyc_application"));
    assertThat(problems(tables, all)).isEmpty();
  }

  @Test
  void 反例_跨模块写会被拦() {
    Set<String> tables = Set.of("customer", "kyc_application", "approval", "doc_seq", "wallet");
    Map<String, String> src = new TreeMap<>();
    src.put("kyc/X.java", "class X { void f() { jdbc.update(\"UPDATE approval SET status = 'X' WHERE id = ?\", id); } }");
    src.put("identity/X.java", "class X { void f() {\n jdbc.update(\"DELETE FROM kyc_application WHERE id = ?\", id);\n"
        + " jdbc.update(\"INSERT IGNORE INTO `kyc_application` (id)\" + \" VALUES (?)\", id); } }");
    src.put("sales/X.java", "class X { void f() { jdbc.update(\"REPLACE INTO \" + \"wallet(id) VALUES (?)\", g(\"x\")); } }");
    List<Write> all = new ArrayList<>(writes(src, tables));
    // 例外名单里的照常用到（不报"用不到"），只看新加的跨模块写
    for (String e : EXCEPTIONS.keySet()) {
      String[] mt = e.split(" -> ");
      all.add(new Write(mt[0], mt[1], "例外"));
    }
    assertThat(problems(tables, all)).containsExactly(
        "identity/X.java:2：identity 模块写了 kyc 模块的表 kyc_application（经 kyc 的 api 调用，或在例外名单里写明原因）",
        "identity/X.java:3：identity 模块写了 kyc 模块的表 kyc_application（经 kyc 的 api 调用，或在例外名单里写明原因）",
        "kyc/X.java:1：kyc 模块写了 approval 模块的表 approval（经 approval 的 api 调用，或在例外名单里写明原因）",
        "sales/X.java:1：sales 模块写了 funds 模块的表 wallet（经 funds 的 api 调用，或在例外名单里写明原因）");
  }

  @Test
  void 反例_不算写表的_注释里的_没登记的表_用不到的例外() {
    Set<String> tables = Set.of("customer", "doc_seq", "brand_new_table");
    String src = "class X {\n // UPDATE customer SET x = 1\n void f() {\n"
        + " q(\"SELECT id FROM customer WHERE id = ? FOR UPDATE\");\n"
        + " q(\"INSERT INTO doc_seq (a) VALUES (1) ON DUPLICATE KEY UPDATE customer = 1\");\n q(\"update customer set x = 1\"); } }";
    List<Write> all = writes(Map.of("kyc/X.java", src), tables);
    assertThat(all).extracting(Write::table).as("注释、FOR UPDATE、ON DUPLICATE KEY UPDATE 都不算；小写关键字认不出（已知）").containsExactly("doc_seq");
    List<String> p = problems(tables, all);
    assertThat(p).contains("表 brand_new_table 没登记归属模块（TableOwnershipTest.OWNER）",
        "kyc/X.java:5：kyc 模块写了 common 模块的表 doc_seq（经 common 的 api 调用，或在例外名单里写明原因）");
    assertThat(p).filteredOn(x -> x.startsWith("例外 ")).hasSize(EXCEPTIONS.size());
  }
}
