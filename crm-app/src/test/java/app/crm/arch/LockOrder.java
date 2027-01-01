package app.crm.arch;

import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.DoWhileLoopTree;
import com.sun.source.tree.EnhancedForLoopTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.ForLoopTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.tree.WhileLoopTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

/**
 * 锁顺序机器检查（项目地图第 4 节第 34 条；锁顺序不一致同类第 4 次，Amos 2026-12-12 同意按 C165 ③ 改成机器检查）。
 *
 * <p><b>做什么</b>：用 JDK 的 Java 编译器把生产代码完整解析、做类型归属（不用正则，ParserFirstTest），从每个方法出发沿调用链按代码先后走，
 * 在<b>事务里</b>记下每一处<b>加锁读</b>（字符串常量 / 拼接里有 {@code FOR UPDATE}、{@code FOR SHARE}、{@code LOCK IN SHARE MODE}）锁的是哪一层，
 * 后锁的层排在同一事务里已经锁过的层前面就报。<b>事务入口</b>：带 {@code @Transactional} 的方法、类上带 {@code @Transactional} 的类的方法、
 * {@code TransactionTemplate.execute / executeWithoutResult} 的 lambda，以及 {@link Registry#extraEntries} 里登记的。
 *
 * <p><b>规则</b>（报错带规则原文和"文件:行"）：
 * <ol>
 *   <li>{@link #R_ORDER}</li>
 *   <li>{@link #R_TABLE}</li>
 *   <li>{@link #R_SITE}</li>
 *   <li>{@link #R_PARSE}</li>
 *   <li>{@link #R_ENTRY}</li>
 *   <li>{@link #R_STALE}</li>
 *   <li>{@link #R_COMPILE}</li>
 * </ol>
 * 另有规则 13 {@link #R_CTE_FIRST}、规则 14 {@link #R_READ_WRITE}、规则 16 {@link #R_WRITE}（{@link #WRITE_LOCKS} 的表 UPDATE / DELETE 也按层查），也进 {@link Result#problems}。
 * <p><b>规则 18</b> {@link #R_GAP_INSERT}（"间隙锁 + 插入"第 3 次，#194 审查 🔴1，C165 ③）：同一事务里先对表 T 加锁读，之后又往 T 插行
 * （INSERT、INSERT IGNORE、INSERT … ON DUPLICATE KEY UPDATE、REPLACE、INSERT … SELECT 都算），就报；只有那句加锁读的 WHERE 里用等值条件
 * 覆盖了 T 的主键或某个唯一键的全部列时不报（{@link #uniqueKeys()}，从迁移解析；等值列要属于被锁的表（按表名 / 别名），JOIN 进来的别的表的列不算；
 * 带索引提示（FORCE / USE / IGNORE INDEX，按 JSqlParser 解析结果判）的一律不豁免（#196 审查 🟡2、复审 🟡A：FORCE INDEX(二级索引) + 主键等值是整个索引 next-key，锁全表））。
 * INSERT 省略 INTO、带 LOW_PRIORITY / DELAYED / HIGH_PRIORITY / IGNORE、开头带注释都认（🟡3）；用 StringBuilder 拼出来的 INSERT 认不出（待办）。
 * 键"规则18 | 锁 加锁的方法（T）→ 插 插行的方法"，结果单独放在 {@link Result#gapInsert}（GapInsertTest），存量冻结在 {@link GapInsertBaseline}（只减不增）。
 * 和规则 15 一样沿调用链走、循环体走两遍。IN 列表、OR、列和列比都不算等值（宁可多报）。
 * <b>已知盲区</b>（口径如此，#194 复审定）：主键 / 唯一键全部列等值的加锁读，要找的行<b>不存在</b>时 InnoDB 也锁间隙，之后插同表照样可能互等；
 * 这种不报（项目索引第 9 节待办）。
 * <p><b>规则 19</b> {@link #R_GATE_FIRST}（crm-gap-insert-legacy#3 ④，规则 18 存量 #5、#13 实测死锁后补的）：事务里对 {@link #GATED} 的表
 * 做会锁间隙的加锁读，或 UPDATE / DELETE / REPLACE 改行（WHERE 没有用等值条件覆盖主键 / 唯一键的全部列，判法同规则 18 的 {@link #uniqueEq}，
 * 单表 UPDATE / DELETE 也解析，多表的一律算锁间隙），之前本事务必须已经加锁读过闸门行所在的表 {@link #GATE_TABLE}；没有就报，
 * 键"规则19 | 入口 入口方法 → 加锁读 / 改行 方法（表）"，结果单独放在 {@link Result#gateFirst}（GateFirstTest），豁免登记在 {@link GateFirstExempt}（上线时为空）。
 * INSERT … SELECT（含 REPLACE、VALUES 里的子查询）读这几张表也算锁间隙（"插入时读"）。只有 {@link #gateRow} 认的那句（单表、主键等值字面量 id = 1、FOR UPDATE、
 * 不带 SKIP LOCKED）才算拿了闸门，记成 {@code ^review_scope_gate#事务层}（按当前分派选择记，另一个处理器实现里拿的不算；REQUIRES_NEW 内层拿的回到外层不算，#203 审查 🟡1）。<b>拦不了</b>：分析器不分支，闸门只在 if 的一边拿也当拿了。
 * <p><b>规则 15</b> {@link #R_SNAP_FIRST}（"RR 快照早于加锁"第 7 次，#161 审查 🔴2，C165 ③）：事务里快照已由之前的普通读定下（不论哪张表、
 * 含 PLAIN_READ_OK 登记的），之后的每一处加锁读都报，键"规则15 | 读 定快照的方法 → 锁 加锁的方法"。结果单独放在 {@link Result#snapFirst}，
 * 没有存量名单、没有豁免（PlainReadFirstTest）。和规则 8～10 一样沿调用链走；{@code REQUIRES_NEW} 在外层事务里被调时按并进外层算（宁可多报）。
 * <p><b>规则 14 查什么、查不到什么</b>（#99 审查 🔴，"RR 快照早于加锁"第 5 次）：只看<b>审批处理器</b>（{@link Registry#subjectLockers} 所在接口的任一方法）
 * 及它调到的方法里的 UPDATE / DELETE / REPLACE——本事务之前普通读过这张表、却没锁过它（没加锁读过、所在层也没锁过）就报；WHERE 里比较 status 的 UPDATE 算带条件、不报，
 * 而且之后本事务再写这张表也不报（改到了就是锁住了）。INSERT 不管（新行不是从快照里选的）。按表比、不按行比：同一张表别的行加锁读过、选行却用普通读的（#99 修的
 * "加锁读了账号却拿普通读选账号"那种半错）查不到，靠 IbApplyConcurrencyDbTest ⑦ 这类并发闸门测；处理器方法自己带 @Transactional、调用方只 requireTx 的路径
 * 检查看不到外层事务，不查（从带事务的入口走到的同一段代码照查）；审批处理器之外的服务全局开过一次有 80 处左右命中，没开。
 *
 * <p><b>加锁前后的普通读</b>（规则 8～11；外包 B4-1 第 2 轮契约 C-4 偶发 409、B4-3 第 1 轮调账处理器，同类第 2 次，C165 ③ 改机器检查）：
 * MySQL 默认可重复读，事务里<b>第一次普通读</b>（不带 FOR UPDATE / SHARE 的 SELECT，读到了表）就定下快照，之后的普通读都读这个快照，
 * 哪怕中间用 FOR UPDATE 锁住了那一行（加锁读本身总读最新的、不定快照）。所以沿同一条调用链再记：
 * <ul>
 *   <li>本事务的快照定下了没有（第一处普通读在哪儿）；</li>
 *   <li>快照定下<b>之后</b>才加锁的表：之后再普通读它 → {@link #R_SNAPSHOT}。快照定下之前就锁好的不报（第一次普通读在加锁之后，快照晚于加锁，B4-1 修好后的写法）；</li>
 *   <li>普通读过的表：之后再对它加锁读 → {@link #R_PEEK}（普通读那一份是加锁前的旧值）；</li>
 *   <li>在 {@link Registry#subjectLockers}（{@code ApprovalTypeHandler#lockSubject}）的实现及它调到的方法里的普通读 → {@link #R_SUBJECT}；</li>
 *   <li>只拿不可变字段（客户号、类型码……）的普通读：在 {@link #PLAIN_READ_OK} 按"调用方法 → 被调方法"登记、写明原因，这次调用里的普通读不报规则 8～10
 *       （照样定快照）；每一条都要用得到 → {@link #R_READ_OK}。</li>
 *   <li>staging 9443546 上已有的违反冻结在 {@link PlainReadBaseline}（键不带行号、不带入口：规则 + 锁 / 读所在的方法），只减不增 → {@link #R_BASELINE}。</li>
 * </ul>
 * 普通读认的是方法里的 SQL 字符串（字面量、拼接、常量），首个词是 SELECT / WITH、没有加锁关键字、读到至少一张表；读到的表用 JSqlParser 找（含子查询、JOIN），
 * 解析不了的按 FROM / JOIN 后面的词认。规则 8～11 的结果放在 {@link Result#plainReads}，和锁顺序的 {@link Result#problems} 分开。
 * <b>查不到 / 宁可多报的</b>：本事务自己 UPDATE 过的行再普通读（读到的是自己改的最新值）也按规则 8 报；按表比、不按行比；
 * ORM、{@code StringBuilder} 拼的 SQL、别的文件里的非常量 SQL 看不到；普通读的结果在 Java 里传来传去（加锁后还在用加锁前读到的对象）只在
 * "同一张表又加锁"时由规则 9 抓到；{@code REQUIRES_NEW} 按并进外层事务算。
 *
 * <p><b>怎么走调用链</b>（PR #24 联合审查 🟡1 后补的四样、PR #25 联合审查 🟡1 / 🟢2 / 🟢3 补的三样标了 ★，每样有只违反一条规则的反例和不该报的用例，LockOrderTest）：
 * <ul>
 *   <li>方法体里的调用、{@code new}、加锁读按在源码里<b>结束的位置</b>排先后（参数先于调用本身，{@code a().b()} 里 a 先于 b）；
 *       调到生产代码里的方法就进去接着走（递归的跳过）。调接口 / 可以被覆盖的方法时，生产代码里每一个覆盖它的实现都算可能，各自走一遍、取锁到的最高层。
 *       {@code REQUIRES_NEW} 的方法在事务里被调时照样展开（外层拿着的锁这时没放，照样要守顺序）。</li>
 *   <li>★ <b>循环走两遍</b>（for、增强 for、while、do-while）：第二遍带着第一遍锁到的最高层，"第二圈回头锁低层"会报。
 *       增强 for 的集合表达式、普通 for 的初始化只算一次（在循环外）。</li>
 *   <li>★ <b>lambda、方法引用按真正执行的地方算</b>：
 *       <ul>
 *         <li>作为参数交给<b>生产代码</b>里的方法：记成被调方法那个参数的值，被调方法里调这个参数（{@code afterLocked.accept(a)}）的地方才展开，
 *             带着被调方法当时已经锁到的层；被调方法把它再传给别的方法照样跟着走。被调方法既没调它、也没把它传出去（存进字段、只调它的 default 方法等）
 *             看不出什么时候执行：保守处理，在被调方法<b>结束的地方</b>展开，带着被调方法锁到的层。</li>
 *         <li>作为参数交给<b>库方法</b>（{@code forEach}、stream、{@code jdbc.query} 等）：在这次调用的地方展开，<b>走两遍</b>（可能被调多次）。
 *             ★ <b>同一条调用链</b>（{@code ids.stream().peek(this::lockCustomer).forEach(this::lockApproval)}，后一段的接收者就是前一段的调用）上
 *             每一段库方法的 lambda / 方法引用按段的先后合成一个循环体，在链尾展开、走两遍（stream 运行时按元素交错执行，和批量领取死锁同形）；</li>
 *         <li>★ <b>只执行一次的库方法走一遍</b>：{@link #ONCE_TYPES}（{@code Optional}、{@code OptionalInt / Long / Double}、{@code Objects} 的全部方法）、
 *             {@code Map} 及其子类型的 {@link #ONCE_MAP_METHODS}（{@code computeIfAbsent / computeIfPresent / compute / merge}）。
 *             一条链上有一段不在名单里就整条走两遍（{@code list.stream().filter(f).findFirst().ifPresent(g)} 按两遍算，宁可多报）。名单外的库方法一律走两遍。</li>
 *         <li>交给 {@code TransactionTemplate.execute / executeWithoutResult}：只走一遍；外面没有事务时这是一个新事务（从空状态走、走完锁都放了），
 *             外面已经在事务里时并进外层事务（带着外层的锁）。所以"循环里每张单一个 {@code tx.execute}"不算一个事务锁多张。</li>
 *         <li>★ <b>有效 final 的局部变量</b>里的 lambda / 方法引用（{@code Consumer<Long> f = id -> ...; c.reject(id, f);}）：按直接传参处理；
 *             直接调它（{@code f.accept(x)}）按调用的地方展开。这个变量被重新赋值、有别的用法（作为返回值、存进字段、调它的 default 方法如 {@code andThen}），
 *             或者一次都没用到的，退回下一条。</li>
 *         <li>不是直接作为参数（赋给字段、作为返回值、上面退回的局部变量）：按它在源码里出现的位置算（看不出什么时候执行）。</li>
 *       </ul></li>
 *   <li>★ <b>同步事件监听</b>：{@code publishEvent(x)} 的地方，把参数类型对得上的 {@code @EventListener} 方法（不含 {@code @TransactionalEventListener}、
 *       {@code @Async} 的）当作在这里调用展开，带着发布方已经持有的锁；监听器自己带 {@code @Transactional}（并进发布方的事务）也一样。
 *       监听器同时也照常作为入口（如果它是）从空状态走一遍。</li>
 *   <li>★ <b>事务外的加锁读不算</b>：从不在事务里的方法（例如 controller）出发也走，调到带 {@code @Transactional} 的方法、{@code tx.execute} 才算进了事务；
 *       事务外执行的加锁读不计层（autocommit，语句结束锁就放），只在事务外走到的按规则 5 报。</li>
 * </ul>
 *
 * <p><b>查不到的（靠审查和真并发用例）</b>：
 * <ul>
 *   <li>只按"层"比，不按行比——同一层里先锁哪一行（多张审批单按单号排）由 {@code LockingReadTest} 规则 4 管；</li>
 *   <li>分支（if / else、try / catch）按源码先后都算走到（宁可多报）；</li>
 *   <li>同一条调用链里中间有终结操作再接着调的（{@code ids.stream().map(f).toList().forEach(g)}：运行时 f 全部执行完才执行 g）也按交错算（宁可多报）；
 *       链拆成几个语句、中间用局部变量接着的（{@code Stream<Long> s = ids.stream().peek(f); s.forEach(g);}）不合并，各段各自走两遍（会漏报）；</li>
 *   <li>{@code UPDATE / INSERT / DELETE} 本身加的行锁、外键检查加的共享锁不算（只看加锁读）；例外是 {@link #WRITE_LOCKS} 登记的表的 UPDATE / DELETE（规则 16）；</li>
 *   <li><b>反射</b>（{@code Method.invoke}、按名字找 bean）调起来的链看不到；{@code @Async}、{@code @TransactionalEventListener}、定时任务、
 *       MQ 之类框架调起来的也看不到入口——这种加锁读走不到任何事务入口，会按规则 5 报，要在 {@link Registry#extraEntries} 登记（登记后从空状态走）；</li>
 *   <li>lambda / 方法引用先存进<b>字段</b>（包括构造参数存进字段、在另一个方法里调）、被重新赋值的局部变量、作为返回值传出去以后再调：
 *       按出现的位置或被调方法结束的地方算，不一定是真正执行的时刻；
 *       {@code @EventListener} 用 {@code classes} 属性指定事件类型（方法没有参数）的、发布 {@code PayloadApplicationEvent} 的不认；</li>
 *   <li>同一个类里自己调自己带 {@code @Transactional} 的方法（不经过 Spring 代理，运行时不开事务）这里按开了事务算；</li>
 *   <li>同一事务里锁过某一行、后面又锁"更低层"但其实是已经锁着的同一行也会报（要么改代码顺序，要么交 Amos 定）。
 *       Amos 定过的例外只有 {@link #RELOCK} 一张表（第 4 批 Q1 A，2026-12-18）：登记的加锁点在<b>本事务已经锁过它那一层</b>时再锁不报；
 *       静态分不出是不是同一行，"同一行"靠调用方先锁好那一行（技术方案 5.5 续第 32～35 行）、审查和真并发用例保证；
 *       "已经锁过"把分支（if / else、try / catch）按都走到算，一个分支里先锁、另一个分支没锁的会漏报（靠审查）。</li>
 * </ul>
 */
final class LockOrder {
  static final String R_ORDER = "规则 1（锁顺序）：同一事务里按全局锁顺序加锁，后锁的层不能排在已经锁过的层前面";
  static final String R_TABLE = "规则 2（登记表）：加锁读锁的表必须登记在全局锁顺序里（LockOrder.ORDER，和项目地图第 4 节第 34 条同一张表）";
  static final String R_SITE = "规则 3（同表多层）：一张表在全局锁顺序里有几层时，锁它的每个方法都要在 SITES 里登记属于哪一层";
  static final String R_PARSE = "规则 4（看得出锁哪张表）：加锁读要能被 SQL 解析器解析，并写明 FOR UPDATE / SHARE OF 别名、别名在 FROM / JOIN 里";
  static final String R_ENTRY = "规则 5（事务入口）：每一处加锁读都要能从事务入口（@Transactional 方法、TransactionTemplate 的 lambda）沿调用链走到、在事务里执行；"
      + "框架调起来、看不到调用链的（反射、@Async、定时任务……），在 EXTRA_ENTRIES 登记入口";
  static final String R_STALE = "规则 6（登记表有效）：SITES、EXTRA_ENTRIES、RELOCK 每一条都要用得到，层名要在全局锁顺序里";
  static final String R_CTE_FIRST = "规则 13（快照没定时的加锁读只按键锁）：MySQL 可重复读下，事务里第一次一致性读才定快照；带 CTE（WITH）、子查询或 JOIN 别的表的加锁读，"
      + "里面那部分（OF 没点名的表）是一致性读，语句一开始（还没等到锁）就把快照定下了，等锁期间别人提交的行之后的普通读都看不到（问题索引\"RR 快照早于加锁\"第 4 次，C165 ③ 升机器检查）。"
      + "快照还没定的时候（事务里还没有过普通读），加锁读只能单表、按主键或唯一键锁一行 / 一组行，不带 WITH、子查询、JOIN；要用 CTE 找行的，先在它前面按主键锁住要排队的那一行"
      + "（如 IbTrees.lockTop），再做别的读。没有豁免名单";
  static final String R_READ_WRITE = "规则 14（不用快照选要改的行）：事务里普通读读的是快照（可能早于本事务的加锁，例如审批中心先普通读了审批单），"
      + "用它选出要改的行、算出要写的值，再写同一张表，等锁期间别人提交的改动会被覆盖或漏掉（#99 审查 🔴，问题索引\"RR 快照早于加锁\"第 5 次）。"
      + "改法：要改的行先用加锁读（FOR UPDATE / SHARE）读出来再改；或者写成带条件的 UPDATE（WHERE 当前值 = 读到的值），改不到的另行处理。没有豁免名单";
  static final String R_COMPILE = "规则 7（解析完整）：被检代码要能完整编译解析（类路径不全时检查会漏，宁可报错）";
  static final String R_SNAPSHOT = "规则 8（加锁后不用普通读）：MySQL 可重复读下，事务里第一次普通读就定下快照；快照定下之后才加锁的表，再用普通读读它，"
      + "读到的是快照里的旧行（不是刚锁住的最新行；契约 C-4 偶发 409 的原因）。改法：要用的字段从加锁读（FOR UPDATE）返回的那一行拿、往下传；"
      + "或者把加锁前的普通读挪到事务外 / 删掉，让加锁排在本事务第一次普通读之前";
  static final String R_PEEK = "规则 9（加锁前的普通读不能当最新）：同一事务里先普通读一张表、再对它加锁读，普通读拿到的是加锁前的旧值，还把快照定在了加锁之前。"
      + "改法：删掉这次普通读，状态等会变的字段一律用加锁读的结果；只拿不可变字段（客户号、类型码）的，在 LockOrder.PLAIN_READ_OK 登记「调用方法 → 被调方法」和原因";
  static final String R_SUBJECT = "规则 10（审批处理器锁业务单只用加锁读）：ApprovalTypeHandler#lockSubject 及它调到的方法里不许用普通读拿业务单——"
      + "审批中心调它之前已经普通读过审批单（ApprovalCenter#lock 的 peek），快照早定了，这里的普通读全是旧快照。"
      + "改法：业务单用 FOR UPDATE 加锁读拿最新行（照出金处理器 WithdrawalRepo#lockForUpdate），把它作为 subject 返回给 onApproved / onRejected；"
      + "只拿不可变字段的普通读在 LockOrder.PLAIN_READ_OK 登记「调用方法 → 被调方法」和原因";
  static final String R_BASELINE = "规则 12（存量名单只减不增）：PlainReadBaseline 只收 staging 9443546 上已有的规则 8～10 违反（Amos 2026-12-19 定：检查先上线，存量冻结，"
      + "第 8 批后的优化列表处理阶段再修）。不在名单里的新违反照报，新代码按规则 8～10 的改法改好，不许往名单里加；名单里已经不再命中的条目要删掉";
  static final String R_SNAP_FIRST = "规则 15（事务里加锁读排在所有普通读之前）：MySQL 可重复读下，事务里第一次普通读（不管读哪张表）就定下整个事务的快照；"
      + "之后再加锁读，锁住的是最新行，但本事务之后的普通读（含调到的别的方法里的）读的仍是加锁之前的快照，并发改过的行看不到"
      + "（\"RR 快照早于加锁\"第 7 次，#161 撤限制：REQUIRES_NEW 回调第一句普通读 recon_diff、之后才锁 customer；规则 8、9 按表比，跨表抓不到）。"
      + "改法：把加锁读挪到本事务第一次普通读之前（先锁、再读）；或把加锁前的普通读挪到事务外。PLAIN_READ_OK 登记的普通读也算（照样定快照）。没有豁免名单";
  static final String R_FK = "规则 17（插带客户外键的行也是锁客户行）：往引用 customer 的表插行，外键检查会给这位客户的客户行加共享锁，等于在「客户行」这一层加锁；"
      + "排在本事务已锁的更低层（资金单、钱包、出金单、审批单……）之后插，就要本事务第一步已经锁过客户行（Amos 2026-12-23 定 B：凡插带客户外键的行、改对账差异的事务，"
      + "第一步先锁客户行；#177 复审 E1～E5、🔴A、🔴B 纯 SQL 实测都是\"先锁单子、后面外键锁客户行 / 改差异\"和\"客户行 → … → 单子\"反向）";
  static final String R_WRITE = "规则 16（改行也是加锁）：UPDATE / DELETE 会给改到的行加排他锁，登记在 WRITE_LOCKS 的表按它所在的层参加规则 1；"
      + "排在本事务已锁的更高层之后改这张表，只有本事务已经锁过登记的\"守护层\"（同一位客户的客户行，或先加锁读锁住了这一行）时放过——改这张表的同一位客户的事务都先锁这一行、在它上面排队"
      + "（#177 审查 🔴1：调账通过\"钱包 → 改差异\"、认领差异\"改差异 → 建资金单\"和扣回监听器\"客户行 → 差异 FOR SHARE → 钱包\"反向死锁，SQL 实测；以前本检查只看加锁读，看不到 UPDATE）。"
      + "INSERT … ON DUPLICATE KEY UPDATE 撞上已有行也算改（#177 复审）；插带客户外键的行见规则 17";
  static final String R_GAP_INSERT = "规则 18（加锁读之后别再插同一张表）：InnoDB 可重复读下，加锁读（FOR UPDATE / FOR SHARE）在普通索引上、或在唯一索引上按范围扫，"
      + "会锁住扫到的记录和它后面的间隙；相邻两位客户锁的是同一段间隙，各自再往这张表插行时，插入意向锁互等对方的间隙锁 → 死锁 1213"
      + "（\"间隙锁 + 插入\"第 3 次：#177 🔴2 IB 申请、#194 🔴1 入金回调 / 补单，纯 SQL 实测）。改法：先插（占位行），再加锁读，最后按主键改；"
      + "或者让加锁读用等值条件覆盖主键 / 唯一键的全部列（只锁一行）。INSERT … ON DUPLICATE KEY UPDATE、REPLACE、INSERT … SELECT 都算插";
  static final String R_GATE_FIRST = "规则 19（碰在审登记和返佣绑定的间隙之前先拿闸门行）：事务里对 review_scope、ib_plan_binding、chain_quota_version、account_attr_log "
      + "做会锁间隙的加锁读或改行（WHERE 没有用等值条件覆盖主键 / 唯一键的全部列），之前本事务必须已经锁了闸门行 review_scope_gate（ReviewScopeOps 的 register / probe / lock / gate）；"
      + "不排队时两张单各锁一段间隙再往对方的间隙里插、或释放登记行要插进对方锁的间隙 → 死锁 1213（crm-gap-insert-legacy#2 实测：#13 IB 申请通过（没选上级）账号交错 20/20、"
      + "#5 发起登记 vs IB 申请撤回 / 驳回释放 7/20；都拿闸门 0/20）。改法：在这之前调 ReviewScopeOps#gate（或走 register / probe / lock）；确实不能排队的逐条登记在 GateFirstExempt 并写原因";
  /** 规则 19 管的表：碰它们的间隙之前要先拿闸门行 */
  static final Set<String> GATED = Set.of("review_scope", "ib_plan_binding", "chain_quota_version", "account_attr_log");
  /** 规则 19 的闸门行所在的表 */
  static final String GATE_TABLE = "review_scope_gate";
  static final String R_READ_OK = "规则 11（普通读登记表有效）：PLAIN_READ_OK 每一条都要对应生产代码里真实的一次调用（「调用方法 → 被调方法」），原因不能空";

  /** 全局锁顺序的一层：名字、这一层锁的表 */
  record Level(String name, Set<String> tables) {}

  /**
   * 全局锁顺序（从先到后；和项目地图第 4 节第 34 条一字不差地对应，改一边要改另一边）。
   * 同一张表出现在两层（staff：超管集合、员工行）的，锁它的方法要在 {@link #SITES} 登记。没有加锁读的层（会话行、审批步骤）也列出来，
   * 以后加了加锁读不用再改这张表。
   */
  static final List<Level> ORDER = List.of(
      new Level("超管集合", Set.of("staff")),
      new Level("角色行", Set.of("role")),
      new Level("角色权限点", Set.of("role_permission")),
      new Level("员工行", Set.of("staff")),
      new Level("会话行", Set.of("admin_session")),
      new Level("客户行", Set.of("customer")),
      // crm-rule15-legacy#1 PR②（规则 15 #8、#12，主会话 12-23 定）：回调记录。入金入账（回调、补单）锁客户行后要按最新的"这笔到账入过账没有"
      // "以前的首次入金冲正过没有"决定入不入、发不发首次入金通知；恢复核对出金看锁住时最新的付款回调。都用 FOR SHARE（走 customer_id / fund_tx_id 索引），
      // 之后才建 / 锁钱包、出金单。写这张表的路径：入账、冲正、重复回调记录（insertCallback）都先锁了同一位客户的客户行；
      // 入金异常处理（DepositExceptionService）只单句 UPDATE finance_status，不拿别的锁。
      // #194 审查 🔴1（SQL 实测死锁）：这两句 FOR SHARE 走普通索引 (customer_id, id)，锁到"下一条记录之前的间隙"；相邻两位客户锁的是同一段间隙，
      // 读完再各自往里插回调记录 → 插入意向锁互等。所以入账事务（回调、补单）锁客户行后<b>先插</b>这次的占位行（PENDING）、再加锁读、最后按主键改结果
      // （TopUpCallbackService.insertPending）。这样只会单向等：插入只等索引里排在前面那位已读过的间隙锁，扫描只等排在后面那位刚插的占位行；
      // 每个事务只插一行、之后不再往这张表插，等待方向一致，形不成环（纯 SQL 20 种交错 × 6 组客户对 0 死锁；TopUpMakeupTest 三条并发用例）。
      // 对账（TopUpArrivalsService、TopUpReconScan）也调 bookedFund，但不在事务里（自动提交，语句结束就放锁）、不插回调记录（代码走查）。
      // 本检查看不到"加锁读之后又往同一个普通索引插"这种写法，靠审查和并发用例（问题索引"间隙锁 + 插入"第 3 次，机器检查记在待办）
      new Level("回调记录", Set.of("provider_callback")),
      // rule15-fix 第 1 个 PR 登记（规则 15 #31、#32、#7）：对账差异。恢复后孤儿差异导入加限制、撤限制、冲正扣回后撤挂起，锁客户行后要按最新的
      // "这位客户还有没处理完的差异"决定加 / 撤，用 FOR SHARE 数（沿 idx_recon_diff_customer 锁这位客户的<b>全部</b>差异行和两边的间隙，不只没处理完的）；
      // 之后才锁限制、钱包、出金单、审批单。
      // 改差异的路径（#177 审查 🔴1 更正：以前这里写"记差异的路径都排在客户行之后、同向"，不对——调账通过是"资金单 → 钱包 → 改差异"、认领是"改差异 → 建资金单"，
      // SQL 实测和上面反向死锁）：现在都先锁同一位客户的客户行；UPDATE / DELETE recon_diff 按规则 16（WRITE_LOCKS）由机器查。
      // INSERT recon_diff 的外键检查对客户行加共享锁、本检查看不到：插差异的路径（入金冲正、对账、导入）靠审查和真并发用例
      new Level("对账差异", Set.of("recon_diff")),
      // 第 5 批 B5-4 登记（#96 审查 🟡2）：客户限制。风控加 / 解除限制先锁客户行再写 restriction；提佣提交、提佣审批通过要在快照已定的事务里看"佣金冻结"的最新状态，
      // 先锁客户行再 FOR SHARE 读 restriction（Restrictions#activeLocked）。排在客户行之后、IB 节点之前：读完限制才去锁钱包、提佣单
      new Level("客户限制", Set.of("restriction")),
      // 第 5 批 B5-6 登记（我方）：IB 申请单（ib_application）。通过 / 驳回 / 撤回时处理器从审批单的 payload 拿客户 id（建单后不变）先锁客户行，
      // 再锁申请单拿最新的拟定上级 / 方案 / 额度，才知道下一步锁哪棵 IB 树；所以排在客户行之后、IB 节点之前（Q1 A 的顺序不变，只在中间插一层）
      new Level("IB 申请单", Set.of("ib_application")),
      // 第 5 批 B5-1 派工前登记（Amos 2026-12-20 定 Q1 A：客户行 → IB 节点（顶级先、按 id）→ 在审登记 → 版本 → 日闸 → 资金单 → …；
      // 技术方案 06-返佣引擎-1.md 6.6 第 31～32 行"先锁顶级 IB 行、锁住后再确认"）。ib_node 分「顶级」「其余」两层，靠 SITES 按方法分（规则 3）：
      // 先按 id 从小到大 FOR UPDATE 锁顶级 IB 行，再 FOR SHARE 读往上每一级重查（契约 H 规矩第 7 条写死的两个方法名）。
      // 只登 B5-1 用到的层（日闸等第 5 批别的块派工前再登，"一块一个登记分支"，任务书 -2 第二节）
      new Level("IB 节点（顶级）", Set.of("ib_node")),
      new Level("IB 节点（其余）", Set.of("ib_node")),
      // 在审登记：契约 H 发起时 / 批准时的加锁读（任务书 -3 B5-1 写死的表名 review_scope）。
      // 层内先闸门行 review_scope_gate（V62，crm-review-scope-deadlock#1：按主键锁一行排队，挡住登记行间隙锁交叉的死锁）、再登记行；层内先后本检查不判，靠 ReviewScopeGateDbTest
      new Level("在审登记", Set.of("review_scope_gate", "review_scope")),
      // 版本：B5-1 的方案、方案版本、格子、链路额度版本 / 人员快照 / 额度、方案绑定段（任务书 -3 B5-1 写死的表名；技术方案 3.11）。
      // 层内顺序（2026-12-20 PR #90 审查 🔴 后登记，和 ReviewRepo、RebateReview.lock 的注释一致）：rebate_plan（方案行）→ plan_version
      // → ib_plan_binding → chain_quota_version，每张表内按 id 从小到大；plan_rule、chain_quota_member、chain_quota 只增不锁。
      // 方案行最先：发起路径（存草稿、提交、应用到 IB）先 PlanRepo#lockPlan 再写 plan_version；复核通过要改方案行，插 ib_plan_binding、
      // 改 chain_quota_version.plan_id 时外键还会对 rebate_plan 加共享锁——复核先锁版本表再碰方案行就和发起路径互等死锁（RebateReviewLockDbTest ①）。
      // 外键检查、触发器这类隐式加锁本检查看不到，层内先后也不判（判定不变，靠审查和上面那个真并发用例）
      new Level("版本", Set.of("rebate_plan", "plan_version", "plan_rule", "chain_quota_version", "chain_quota_member", "chain_quota", "ib_plan_binding")),
      // #99 审查 🔴 登记（技术方案 6.6 第 31 行"最后锁账号"）：交易账号和当前归属段。IB 申请通过 / 换上级要按最新的归属选"跟着客户走的账号"再搬，
      // 选和搬之前先锁：mt_account（这位客户的账号，FOR SHARE，挡住同时新开账号）→ account_attr_log（这些账号当前的段，FOR UPDATE）。
      // 排在 IB 节点、版本之后：锁账号的事务都先锁了客户行和 IB 结构；账号归属变更（MT_OWN）只锁客户行、不锁这两张表（靠客户行排队）
      new Level("账号", Set.of("mt_account", "account_attr_log")),
      // 第 5 批 B5-2 登记（Q1 A 的"版本 → 日闸"）：算佣写明细的事务对成交所在服务器日的 day_gate 行 FOR SHARE（技术方案 6.5、7.1 第 4 步），
      // 日结关闸（B5-3）改这一行。算佣只普通读版本表、不锁，所以日闸排在版本之后不会反向
      new Level("日闸", Set.of("day_gate")),
      // 规则 15 存量 #14（crm-rule15-legacy#1，PR④，主会话定方案）：佣金明细。算佣是"客户行 → 日闸 → 插明细"，日结每个 IB 一个事务是
      // "客户行 → 客户限制 → 改明细为已结 → FOR SHARE 汇总（SettlementService.SUM_SQL，带 ib_id / settle_day / status 走 idx_commission_item_ib_settle）→ 资金单 → 钱包"。
      // 两条路径都同向：排在日闸之后、资金单之前。别的读明细的地方（对账、查询、提佣核对、健康检查、关闸前核对）都是普通读、不加锁
      new Level("佣金明细", Set.of("commission_item")),
      // 第 3 批 B3-5 派工前登记：划转 / 互转的资金单（技术方案 4.2 第 1 条"原子认领：fund_tx 在一个事务里 SELECT … FOR UPDATE"、4.1 末尾"处理回包时先锁单、看当前状态"）
      // 排在钱包之前：认领 / 处理结果都是"先锁单看状态 → 再调 WalletOps（freeze / settleFrozen / unfreeze / credit）"，而 WalletOps 每个函数自己锁钱包行
      // （契约 A 第 2 条，接口不能改），钱包排在前面就只能"锁钱包 → 锁单 → 再锁钱包"，同一事务重锁低层会被规则 1 报。
      // 出金单（第 4 批）技术方案 5.5 续写的是"钱包行 → 出金单"，和这里相反：Amos 2026-12-18 定 Q1 A，fund_tx 在钱包之后再登记一层「出金单」（见下），
      // 两层靠 SITES 按方法分（规则 3）：划转 / 互转锁 fund_tx 的方法登记「资金单」，出金锁 fund_tx 的方法登记「出金单」。两层锁的是 fund_tx 里不相交的两组行
      // （划转 / 互转的单 vs 出金单，type 不同），各自顺序一致；一个事务两种都锁时（B4-6 还清欠款：划转单 → 钱包 → 出金单 → 挂起原因）也和这条链同向。
      new Level("资金单", Set.of("fund_tx")),
      // 资金第 4 条（crm-batch-b#1，V81）：MT5 同单号多笔选一笔记完成的待复核记录。复核通过 / 驳回 / 撤回在 lockSubject 里"客户行 → 资金单 → 选笔行 FOR UPDATE → 主钱包"，
      // 人工标完成 / 标失败在锁完资金单后 FOR SHARE 看有没有待复核的选择（之后才动钱包）；提交只插行（唯一键 pending_key 防两个待复核），不加锁读
      new Level("同单号选笔", Set.of("transfer_dup_pick")),
      // 第 3 批 B3-2 登记（项目地图第 34 条外包 85f9114 已按这个位置写）：技术方案 5.5 续"钱包行 → 出金单 → 审批单 → 挂起原因行"，5.7 第一次入金"先锁客户行"，所以在客户行之后、审批单之前
      new Level("钱包", Set.of("wallet")),
      // 第 4 批派工前登记（Amos 2026-12-18 定 Q1 A）：技术方案 5.5 续"钱包行 → 出金单 → 审批单 → 挂起原因行"（`05-资金与钱包-5.md` 第 32 行）。
      // 出金的 applyPayout、审批通过 / 拒绝、客户撤回、重发都"先锁钱包行再锁出金单"（同上第 33～35 行），之后 WalletOps 自己再锁同一钱包行：见 RELOCK。
      new Level("出金单", Set.of("fund_tx")),
      // 第 5 批 B5-4 登记（Q1 A：… 钱包 → 出金单 → 提佣单 → 日结单 …；任务书 -4 B5-4 写死的方法名）：提佣单也在 fund_tx（类型 COMMISSION_WITHDRAW），
      // 和出金单、划转单是不相交的几组行，靠 SITES 按方法分（规则 3）。通过 / 驳回 / 撤回：先按钱包 id 从小到大锁佣金钱包和主钱包（技术方案 6.11），再锁提佣单，
      // 之后 WalletOps 的 settleFrozen / credit / unfreeze 再锁本事务已锁的同一钱包行（RELOCK）；提交只插提佣单、不加锁读（fund_tx 没有外键，不给别的行加隐式锁）
      new Level("提佣单", Set.of("fund_tx")),
      // 第 5 批 B5-3 登记（Q1 A：… 钱包 → 出金单 → 提佣单 → 日结单 → 钱包流水 …；「提佣单」层 B5-4 登记）：日结每个 IB 一个事务"客户行 → 钱包（credit）"，
      // 日结单本块只插、不加锁读；B5-8 解冻入账在钱包之后锁日结单。插 settlement 不带外键（不给客户行、IB 行加隐式共享锁）
      new Level("日结单", Set.of("settlement")),
      // 第 4 批 B4-4 登记（主会话 2026-12-19）：审批通过前复核"补单入账 24 小时"（技术方案 5.5 第 18 行"余额 − 受限额 ≥ 全部冻结"），
      // 在 lockSubject 里锁完钱包行、出金单之后，用 FOR SHARE 读这个钱包近 24 小时补单的 CREDIT 流水（审批中心加锁前已普通读过，快照已定，所以必须加锁读）；
      // 排在审批单之前：流水只在持有钱包行锁时写入，锁完钱包再读流水和所有写流水的路径同向。
      new Level("钱包流水", Set.of("wallet_ledger")),
      new Level("认证单", Set.of("kyc_application")),
      new Level("审批单", Set.of("approval")),
      // crm-rule15-legacy#1 PR② 登记（主会话定，代码设计、不放宽检查）：审批通过事务里锁完审批单后要看的两张核对表，加锁读（FOR SHARE）：
      // cwd_review（提佣通过比核对指纹，CommissionWithdrawalRepo#reviewLocked）、restore_state（调账通过看恢复待确认，RestoreStateRepo#pendingLocked）。
      // 之后处理器还要锁钱包、出金挂起，以前普通读定了快照（规则 15）。写这两张表的路径不拿别的锁：打开核对页 saveReview 自动提交、确认恢复事务只改 restore_state + 审计，
      // 所以不会和审批事务反向等锁（审查用 SQL 实测"确认恢复 vs 调账通过""saveReview vs 提佣通过"）
      new Level("审批时核对", Set.of("cwd_review", "restore_state")),
      // payout_suspend：第 4 批 B4-6 的待付款挂起原因表（技术方案 5.5 续第 20～23 行，任务书写死的表名），和审批阶段的 approval_suspend 同一层"挂起原因行"
      new Level("审批步骤 / 挂起原因", Set.of("approval_step", "approval_suspend", "payout_suspend")),
      new Level("提醒邮箱", Set.of("alert_recipient")),
      new Level("MT5 登录号池", Set.of("mt_login_pool")),
      // prod-blockers②（#195，#187 复核 🟡1）登记：后台 IP 白名单。`crm admin-ip remove` 在一个事务里先 FOR UPDATE 锁全表、再判"是不是最后一行"再删，
      // 两人同时删不会把表删空；这个事务只锁这一张表（之后只写审计），别的事务不锁它，放在最后
      new Level("后台 IP 白名单", Set.of("admin_ip_allow")));

  /** 同表多层的加锁点：方法（类的二进制名#方法名）→ 层名 */
  static final Map<String, String> SITES = Map.ofEntries(
      Map.entry("app.crm.admin.auth.StaffAuthRepo#lockActiveSuperAdmins", "超管集合"),
      Map.entry("app.crm.admin.auth.StaffAuthRepo#lockSuperAdminRows", "超管集合"),
      Map.entry("app.crm.admin.auth.StaffAuthRepo#byIdForUpdate", "员工行"),
      Map.entry("app.crm.admin.auth.StaffAuthRepo#reviewerForShare", "员工行"),
      // fund_tx 有「资金单」「出金单」两层以后（第 4 批 Q1 A），第 3 批划转 / 互转锁 fund_tx 的三处登记「资金单」，顺序和以前一样（资金单 → 钱包）
      Map.entry("app.crm.funds.transfer.TransferService#claim", "资金单"),
      Map.entry("app.crm.funds.transfer.TransferService#toRestoreManual", "资金单"), // 第 7 批 B7-4
      Map.entry("app.crm.funds.transfer.TransferService#lock", "资金单"),
      Map.entry("app.crm.funds.transfer.TransferService#unfrozenAtLocked", "资金单"),
      Map.entry("app.crm.funds.transfer.AccountTransferService#lock", "资金单"),
      // rule15-fix #3：入金冲正先锁入金单（客户行 → 资金单 → 钱包；入金单和划转单是不相交的两组行）
      Map.entry("app.crm.funds.internal.FundTxServiceImpl#lockDepositForReversal", "资金单"),
      // 第 4 批派工前登记（不合并的登记分支；方法名照第 4 批任务书（三）B4-1 写死的）：出金锁出金单只经这一个方法，在钱包之后（Q1 A）。
      // 外包实现之前这个方法不存在，规则 6 会报"没有对应的加锁读"，所以不进 staging
      Map.entry("app.crm.funds.withdraw.WithdrawalRepo#lockForUpdate", "出金单"),
      // 第 4 批 B4-6 派工前登记（不合并的登记分支，外包实现前方法不存在、规则 6 会红）：风控加限制、入金冲正按客户挂起时，
      // 锁这个客户待审批 / 待付款的出金单（ORDER BY f.id 从小到大、FOR UPDATE OF f），在钱包之后（技术方案 5.5 续第 32～36 行；Amos 2026-12-20 Q-D3 A）
      Map.entry("app.crm.funds.withdraw.WithdrawalRepo#lockOpenByCustomer", "出金单"),
      // 第 5 批 B5-4：提佣单只经这一个方法锁（任务书 -4 B5-4 写死的名字），在钱包之后（Q1 A）
      Map.entry("app.crm.rebate.internal.CommissionWithdrawalRepo#lockForUpdate", "提佣单"),
      // rule15-fix #9：冻结 / 解冻佣金按客户锁待审提佣单（以前普通读）
      Map.entry("app.crm.rebate.internal.CommissionWithdrawalRepo#lockPendingByCustomer", "提佣单"),
      // 第 5 批 B5-1 派工前登记（不合并的登记分支，外包实现前方法不存在、规则 6 会红）：契约 H 规矩第 7 条写死的方法名（Q1 A）
      Map.entry("app.crm.ib.internal.IbTreeRepo#lockTops", "IB 节点（顶级）"),
      Map.entry("app.crm.ib.internal.IbTreeRepo#lockNodes", "IB 节点（其余）"),
      // 第 5 批 B5-6（我方）：事务第一句只按主键锁一个顶级（不带 CTE，快照定在拿到锁之后）
      Map.entry("app.crm.ib.internal.IbTreeRepo#lockTop", "IB 节点（顶级）"));

  /**
   * 同一事务里可以"再锁一次已经锁过的层"的加锁点：方法（类的二进制名#方法名）→ 层名（Amos 2026-12-18 定第 4 批 Q1 A：锁顺序检查放过"同一行重锁"）。
   * 只在<b>本事务已经锁过这一层</b>、而且先锁的那一刻调用链上每个多实现调用（接口的几个实现）选的实现现在也都选着时放过
   * （出金处理器的 {@code lockSubject} 锁了钱包，只放过出金处理器自己的 {@code onRejected} 里再锁；没锁过、或是别的处理器里第一次锁，照报规则 1）；别的加锁点照旧，"锁过审批单再锁业务单"之类仍报（{@code ApprovalTypeHandler} 传结果的写法不变）。
   * <ul>
   *   <li>{@code WalletOpsImpl#lock}：契约 A 第 2 条，WalletOps 每个函数自己 {@code FOR UPDATE} 锁钱包行、接口不能改；出金按技术方案先锁钱包行再锁出金单、审批单，
   *       之后 {@code unfreeze / settleFrozen} 再锁的是本事务已锁着的同一钱包行（InnoDB 同一事务重复加 X 锁不等待，不会因此死锁）。
   *       调用方必须先锁同一行（同一客户同一种钱包），这一点静态查不到，靠审查和每个方向的真并发用例。</li>
   *   <li>{@code WithdrawalRepo#lockWallet}：第 4 批 B4-6 派工前登记（技术方案 5.5 续第 32～36 行；Amos 2026-12-20 Q-D3 A）。契约 D 规矩第 9 条：
   *       挂起原因的加、撤（{@code WithdrawalSuspendOps#add / remove / addForCustomer / removeForCustomer}）自己先锁这个客户的主钱包行，
   *       从自动再发（锁里查到欠款 / 限制出金再加原因）、风控加限制 / 解除（先锁客户行、钱包行再按客户挂起）进来时本事务已锁过同一钱包行，是同一行重锁。
   *       欠款还清在 {@code WalletOpsImpl} 里撤"欠款"只锁挂起原因行（Q-D3 A），不走这里。</li>
   * </ul>
   */
  static final Map<String, String> RELOCK = Map.of(
      "app.crm.funds.internal.WalletOpsImpl#lock", "钱包",
      "app.crm.funds.withdraw.WithdrawalRepo#lockWallet", "钱包");

  /**
   * 看不到调用链的事务入口：方法（类的二进制名#方法名）→ 原因。
   * 现在没有。第 3 批 B3-2 时登记过 {@code WalletOpsImpl} 六个记账函数（契约 A 要求在调用方事务里调、当时生产代码还没有调用方；Amos 2026-12-17 同意），
   * B3-3 回调入账在 {@code TransactionTemplate} 里调 {@code WalletOps.credit} 以后，钱包行的加锁读（{@code WalletOpsImpl#lock}）从真实入口走得到，按约定删掉。
   */
  static final Map<String, String> EXTRA_ENTRIES = Map.of();

  /**
   * UPDATE / DELETE 也算加锁的表（规则 16）：表 → 守护层（任一）。改这张表按它在 {@link #ORDER} 里的层参加锁顺序检查；排在已锁的更高层之后改的，
   * 本事务已锁过任一守护层就不报：客户行（同一位客户的改动都先在客户行上排队），或这张表自己那一层（先加锁读锁住了要改的那一行再改，
   * 如认不出客户的孤儿付款复核：lockSubject 先锁差异行；静态分不出是不是同一行，同 RELOCK，靠审查）。
   * <ul>
   *   <li>{@code recon_diff}（#177 审查 🔴1）：扣回监听器、恢复后孤儿差异导入是"客户行 → 对账差异 FOR SHARE → 限制 / 钱包"，
   *       改差异的路径（调账通过 / 恢复后执行标差异已处理、认领差异）要么在客户行之后、别的层之前改，要么先锁同一位客户的客户行。
   *       认不出客户的差异（customer_id 为空）不会被按客户的 FOR SHARE 锁到，领取、放回、标已处理这些只改差异一行的短事务也不再锁别的层。</li>
   * </ul>
   */
  static final Map<String, List<String>> WRITE_LOCKS = Map.of("recon_diff", List.of("客户行", "对账差异"));

  /**
   * 引用 customer(id) 的表（规则 17）：插行时外键检查给客户行加共享锁。和迁移里的 FOREIGN KEY … REFERENCES customer 一致，
   * {@code LockOrderTest} 用测试库的 information_schema 核对（新加外键要登记在这里）
   */
  static final Map<String, String> FK_CUSTOMER = Map.ofEntries(Map.entry("customer", "parent_ib_id"), Map.entry("customer_agreement", "customer_id"),
      Map.entry("customer_note", "customer_id"), Map.entry("customer_notice", "customer_id"), Map.entry("customer_session", "customer_id"),
      Map.entry("ib_node", "customer_id"), Map.entry("kyc_application", "customer_id"), Map.entry("perf_event", "customer_id"),
      Map.entry("provider_callback", "customer_id"), Map.entry("recon_diff", "customer_id"), Map.entry("restriction", "customer_id"),
      Map.entry("sales_assignment_log", "customer_id"), Map.entry("wallet", "customer_id"), Map.entry("withdraw_address_block", "customer_id"));

  /**
   * 规则 17：这句写会不会给某位客户的客户行加外键共享锁，会的返回写的表，不会的返回 null。
   * <ul>
   *   <li>{@code INSERT [IGNORE] INTO t (列…) VALUES (…)}，t 在 {@link #FK_CUSTOMER}：外键列不在列清单里（默认 NULL），或 VALUES 里对应的值是字面量 NULL
   *       → 可证明没有客户，不算；别的（占位符、表达式、INSERT … SELECT）都算；</li>
   *   <li>{@code UPDATE t SET … 外键列 = …}：外键列被改（customer.parent_ib_id 换上级、子表换客户），新值不是字面量 NULL 就算。</li>
   * </ul>
   */
  static String fkLockTable(String sql) {
    String t = insertTable(sql);
    if (t != null) {
      String col = FK_CUSTOMER.get(t);
      if (col == null) return null;
      String v = insertValue(sql, col);
      return v == null || v.equalsIgnoreCase("NULL") ? null : t;
    }
    t = writtenTable(sql);
    if (t == null || !words(sql).get(0).equals("UPDATE")) return null;
    String col = FK_CUSTOMER.get(t);
    if (col == null) return null;
    String v = setValue(sql, col);
    return v == null || v.equalsIgnoreCase("NULL") ? null : t;
  }

  /** INSERT 里某一列的值（原文、去空白）；列不在列清单里返回 null；INSERT … SELECT 等认不出 VALUES 的返回 "?"（按有客户算） */
  static String insertValue(String sql, String col) {
    String u = sql.toUpperCase(Locale.ROOT);
    int open = u.indexOf('(');
    int vals = u.indexOf("VALUES");
    if (open < 0 || (vals >= 0 && open > vals)) return "?";
    int close = matching(sql, open);
    if (close < 0) return "?";
    List<String> cols = splitTop(sql.substring(open + 1, close));
    int k = -1;
    for (int i = 0; i < cols.size(); i++) if (cols.get(i).strip().replace("`", "").equalsIgnoreCase(col)) k = i;
    if (k < 0) return null;
    if (vals < 0) return "?";
    int vo = sql.indexOf('(', vals);
    int vc = vo < 0 ? -1 : matching(sql, vo);
    if (vc < 0) return "?";
    List<String> vs = splitTop(sql.substring(vo + 1, vc));
    return k < vs.size() ? vs.get(k).strip() : "?";
  }

  /** UPDATE 的 SET 里某一列的新值（原文、去空白）；没改这一列返回 null */
  static String setValue(String sql, String col) {
    String u = sql.toUpperCase(Locale.ROOT);
    int set = u.indexOf(" SET ");
    if (set < 0) return null;
    int where = u.indexOf(" WHERE ", set);
    for (String a : splitTop(sql.substring(set + 5, where < 0 ? sql.length() : where))) {
      int eq = a.indexOf('=');
      if (eq < 0) continue;
      String lhs = a.substring(0, eq).strip().replace("`", "");
      if (lhs.contains(".")) lhs = lhs.substring(lhs.lastIndexOf('.') + 1);
      if (lhs.equalsIgnoreCase(col)) return a.substring(eq + 1).strip();
    }
    return null;
  }

  private static int matching(String s, int open) {
    int depth = 0;
    for (int i = open; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '(') depth++;
      else if (c == ')' && --depth == 0) return i;
    }
    return -1;
  }

  /** 按顶层逗号切（括号里的、引号里的逗号不切） */
  private static List<String> splitTop(String s) {
    List<String> out = new ArrayList<>();
    int depth = 0;
    boolean quote = false;
    int from = 0;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '\'') quote = !quote;
      else if (!quote && c == '(') depth++;
      else if (!quote && c == ')') depth--;
      else if (!quote && depth == 0 && c == ',') {
        out.add(s.substring(from, i));
        from = i + 1;
      }
    }
    out.add(s.substring(from));
    return out;
  }

  /**
   * {@code INSERT [LOW_PRIORITY | DELAYED | HIGH_PRIORITY] [IGNORE] [INTO] t …}（含 ODKU、INSERT … SELECT）插的表（小写、去库名、去反引号）；
   * 开头的注释先去掉（#196 审查 🟡3：省略 INTO、带修饰词、开头注释都要认）；别的返回 null
   */
  static String insertTable(String sql) {
    return tableAfter(sql, "INSERT");
  }

  /** {@code verb [修饰词…] [INTO] t} 里的表：verb 是 INSERT 或 REPLACE */
  private static String tableAfter(String sql, String verb) {
    String text = stripComments(sql);
    List<String> w = words(text);
    if (w.size() < 2 || !w.get(0).equals(verb)) return null;
    int i = 1;
    while (i < w.size() && Set.of("LOW_PRIORITY", "DELAYED", "HIGH_PRIORITY", "IGNORE").contains(w.get(i))) i++;
    if (i < w.size() && w.get(i).equals("INTO")) i++;
    if (i >= w.size()) return null;
    String t = w.get(i);
    // 库名点号：反引号去掉再比（crm.`t` 也认成 t，#194 复审 🟡1 规则 18 的绕过用例）
    if (i + 1 < w.size() && text.replace("`", "").toUpperCase(Locale.ROOT).contains(t + "." + w.get(i + 1))) t = w.get(i + 1);
    return t.toLowerCase(Locale.ROOT);
  }

  /** 去掉 SQL 里的注释（{@code /* … *}{@code /}、{@code -- } 到行尾、{@code #} 到行尾），引号里的不动 */
  static String stripComments(String sql) {
    return String.join(" ", sqlStatements(sql + "\n")).strip();
  }

  /** 调试：-Dlockorder.dump=true 时把每个入口里插带客户外键的行、改对账差异的地方列出来（入口、表、之前锁到的层、守没守住） */
  static final List<String> DUMP = java.util.Collections.synchronizedList(new ArrayList<>());

  /** 审批处理器"锁业务单"的接口方法（类的二进制名#方法名）：生产代码里每个实现及它调到的方法按规则 10 查普通读 */
  static final Set<String> SUBJECT_LOCKERS = Set.of("app.crm.approval.api.ApprovalTypeHandler#lockSubject");

  /**
   * 只拿不可变字段的普通读（规则 9、10、8 不报；照样定快照）："调用方法 → 被调方法"（类的二进制名#方法名，被调方法写声明它的类或实现类都认）→ 原因。
   * 只许登记读不可变字段（客户号、类型码、发起人、关联单号）的调用；读状态、金额等会变的字段不许登记，要改成加锁读。
   */
  static final Map<String, String> PLAIN_READ_OK = Map.of(
      "app.crm.approval.api.ApprovalCenter#inTx → app.crm.approval.internal.ApprovalRepo#peek",
      "审批中心锁之前看一眼审批单：只用类型码（找处理器）、关联单号、发起人（判看不看得到），这几个字段建单后不变；状态等一律用随后 lockForUpdate 锁住的那一行",
      // 第 5 批 B5-6 登记（我方）：IB 申请通过时把"上级 IB 节点 id ↔ 上级客户 id"互转（customer.parent_ib_id 存客户 id、ib_node.parent_ib_id 存节点 id）
      "app.crm.ib.internal.IbApplyHandler#onApproved → app.crm.ib.internal.IbApplyRepo#customerOfNode",
      "只读 ib_node.customer_id：IB 节点和客户一一对应，建了不改（没有改 customer_id 的写法）；所选上级在 lockSubject 的 probe 里已锁住、确认存在。状态、上级一律用锁住时的",
      "app.crm.ib.internal.IbApplyHandler#onApproved → app.crm.ib.internal.IbApplyRepo#nodeOfCustomer",
      "只读 ib_node.id（按 customer_id）：客户默认上级（客户 id）对应的 IB 节点，一一对应、建了不改；只用来比「所选上级是不是现在的默认上级」，状态、上级一律用锁住时的",
      // 第 6 批 B6-10 登记（我方）：注册时分到销售发 E-03 站内信，写客户号
      "app.crm.sales.internal.SalesRepo#firstSegment → app.crm.sales.internal.SalesRepo#customerNo",
      "只读 customer.customer_no 写进给销售的站内信（说明书 32 的 E-03）：客户号建了不改；分配用的销售、来源都是本方法自己算的，不从这次读拿");

  record Registry(List<Level> order, Map<String, String> sites, Map<String, String> extraEntries, Map<String, String> relock,
      Set<String> subjectLockers, Map<String, String> plainReadOk, Map<String, String> plainReadBaseline) {
    Registry(List<Level> order, Map<String, String> sites, Map<String, String> extraEntries, Map<String, String> relock,
        Set<String> subjectLockers, Map<String, String> plainReadOk) {
      this(order, sites, extraEntries, relock, subjectLockers, plainReadOk, Map.of());
    }

    /** 不带 RELOCK 的登记表（反例用；生产用 {@link #production}） */
    Registry(List<Level> order, Map<String, String> sites, Map<String, String> extraEntries) {
      this(order, sites, extraEntries, Map.of());
    }

    /** 不带普通读登记的（锁顺序反例用） */
    Registry(List<Level> order, Map<String, String> sites, Map<String, String> extraEntries, Map<String, String> relock) {
      this(order, sites, extraEntries, relock, SUBJECT_LOCKERS, Map.of());
    }

    static Registry production() {
      return new Registry(ORDER, SITES, EXTRA_ENTRIES, RELOCK, SUBJECT_LOCKERS, PLAIN_READ_OK, PlainReadBaseline.ENTRIES);
    }

    String orderText() {
      StringBuilder b = new StringBuilder();
      for (Level l : order) b.append(b.isEmpty() ? "" : " → ").append(l.name());
      return b.toString();
    }
  }

  /**
   * 分析结果：锁顺序违规（规则 1～7，每条一行）、扫到的加锁点数、入口数；加锁前后普通读的违规（规则 8～11）、扫到的普通读数；
   * 规则 15（快照定下之后才加锁，不论哪张表）单独一份 {@code snapFirst}，没有存量名单、没有登记豁免（PlainReadFirstTest）
   */
  record Result(List<String> problems, int lockSites, int entries, List<String> plainReads, int readSites, List<String> snapFirst, List<String> gapInsert,
      List<String> gateFirst) {
    Result(List<String> problems, int lockSites, int entries) {
      this(problems, lockSites, entries, List.of(), 0, List.of(), List.of(), List.of());
    }
  }

  // ------------------------------------------------------------------ 内部结构

  private enum Kind {
    /** 加锁读 */
    LOCK,
    /** 调用（方法、构造器、不是参数的方法引用） */
    CALL,
    /** 调函数式参数（{@code afterLocked.accept(a)}） */
    PARAM,
    /** 循环体（走两遍） */
    LOOP,
    /** 不是参数的 lambda：按出现的位置执行一次 */
    INLINE,
    /** 普通读（不加锁的 SELECT，读到的表在 tables） */
    READ,
    /** 改已有行的写（UPDATE / DELETE / REPLACE，写的表在 tables，规则 14） */
    WRITE,
    /** 插行（INSERT / INSERT IGNORE / ODKU / REPLACE / INSERT … SELECT，插的表在 tables，规则 18） */
    INSERT
  }

  /**
   * 方法体 / lambda 体 / 循环体里的一件事，pos 是结束位置。CALL 的 args 每个位置是：lambda（{@link MInfo}）、方法引用（{@link ExecutableElement}）、
   * 函数式参数（{@link VariableElement}）或 null。
   */
  private static final class Event {
    final Kind kind;
    final long pos;
    final String where;
    String sql;
    Set<String> tables = Set.of();
    ExecutableElement target;
    List<Object> args = List.of();
    boolean txTemplate;
    /** 规则 16：这个 LOCK 是 WRITE_LOCKS 表的 UPDATE / DELETE（不是加锁读） */
    boolean write;
    /** 规则 17：这个 LOCK 是往 {@link #FK_CUSTOMER} 的表插行（外键检查给客户行加共享锁）；值是插的表 */
    String fkChild;
    TypeMirror published;
    VariableElement param;
    MInfo body;
    /** 同一条调用链（{@code a.stream().peek(f).forEach(g)}）里排在它前面的调用；chained = 它后面还接着调用（库方法的 lambda 留到链尾一起展开） */
    List<Event> chain = List.of();
    boolean chained;

    Event(Kind kind, long pos, String where) {
      this.kind = kind;
      this.pos = pos;
      this.where = where;
    }
  }

  /** 一个方法（或 lambda 体、循环体：lambda = true / loop = true，el、key 用所在的方法） */
  private static final class MInfo {
    final ExecutableElement el;
    final String key;
    final String where;
    final List<Event> events = new ArrayList<>();
    /** 带 @Transactional（方法或类上） */
    boolean tx;
    /** 调了 TransactionTemplate.execute / executeWithoutResult */
    boolean template;
    /** 规则 19（#203 审查 🟡1）：@Transactional(propagation = REQUIRES_NEW)（方法上，或方法没写、类上写的）——里面拿的闸门行出来就放了 */
    boolean requiresNew;
    boolean extra;
    /** 同步 @EventListener 监听的事件类型（不是监听器为 null） */
    TypeMirror listens;
    final boolean lambda;

    MInfo(ExecutableElement el, String key, String where, boolean lambda) {
      this.el = el;
      this.key = key;
      this.where = where;
      this.lambda = lambda;
    }

    boolean entry() {
      return tx || template || extra;
    }
  }

  /** 加锁点：所在方法、位置、SQL；解析出的层（-1 = 有问题，problem 写原因） */
  private record Site(String method, String where, String sql, int level, String table) {}

  /**
   * 走到某处时锁到的最高层、在哪儿锁的，以及本事务里锁过的层（给 {@link #RELOCK} 用）：每一项是"层号@分派选择"，分派选择是锁的那一刻调用链上
   * 每个多实现调用选了哪个实现（{@code 接口=实现类}，排好序逗号连），见 {@link Walker#ctx}。
   */
  private record State(int level, String where, Set<String> held, String snap, Map<String, String> locked, Map<String, String> read) {
    State(int level, String where, Set<String> held) {
      this(level, where, held, null, Map.of(), Map.of());
    }

    /** 换锁到的层，普通读的记录照带 */
    State at(int level, String where, Set<String> held) {
      return new State(level, where, held, snap, locked, read);
    }

    String key() {
      return level + "|" + where + "|" + String.join(";", new java.util.TreeSet<>(held)) + "|" + snap + "|" + new java.util.TreeMap<>(locked) + "|" + new java.util.TreeMap<>(read);
    }
  }

  /** 走的时候一个函数式参数的值：lambda（MInfo，带它定义时所在方法的参数值 env）或方法引用（ExecutableElement） */
  private record Bound(Object fn, Map<VariableElement, List<Bound>> env) {}

  private static final Set<String> TX_TEMPLATES = Set.of(
      "org.springframework.transaction.support.TransactionTemplate", "org.springframework.transaction.support.TransactionOperations");
  private static final Set<String> TX_ANNOTATIONS = Set.of(
      "org.springframework.transaction.annotation.Transactional", "jakarta.transaction.Transactional");
  /** 只执行一次的库方法（见 {@link Walker#once}；文件头"怎么走调用链"） */
  static final Set<String> ONCE_TYPES = Set.of("java.util.Optional", "java.util.OptionalInt", "java.util.OptionalLong", "java.util.OptionalDouble", "java.util.Objects");
  static final Set<String> ONCE_MAP_METHODS = Set.of("computeIfAbsent", "computeIfPresent", "compute", "merge");
  private static final String EVENT_LISTENER = "org.springframework.context.event.EventListener";
  private static final String ASYNC = "org.springframework.scheduling.annotation.Async";
  private static final Set<String> PUBLISHERS = Set.of("org.springframework.context.ApplicationEventPublisher", "org.springframework.context.ApplicationContext",
      "org.springframework.context.ConfigurableApplicationContext", "org.springframework.context.support.AbstractApplicationContext");

  // ------------------------------------------------------------------ 入口

  /**
   * 分析一组源码（相对路径 → 内容，例如 {@code app/crm/kyc/internal/KycService.java}）。classpath 给编译用（Spring 等依赖）。
   */
  static Result analyze(Map<String, String> sources, String classpath, Registry reg) {
    List<String> problems = new ArrayList<>();
    JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
    List<JavaFileObject> objs = new ArrayList<>();
    sources.forEach((name, src) -> objs.add(new SimpleJavaFileObject(URI.create("string:///" + name), JavaFileObject.Kind.SOURCE) {
      @Override
      public CharSequence getCharContent(boolean ignoreEncodingErrors) {
        return src;
      }
    }));
    List<String> errors = new ArrayList<>();
    JavacTask task = (JavacTask) jc.getTask(null, null, d -> {
      if (d.getKind() == Diagnostic.Kind.ERROR) {
        String src = d.getSource() == null ? "?" : d.getSource().toUri().getPath().substring(1);
        errors.add(src + ":" + d.getLineNumber() + " " + d.getMessage(Locale.ROOT));
      }
    }, List.of("-proc:none", "-implicit:none", "-Xlint:none", "-classpath", classpath), null, objs);
    Iterable<? extends CompilationUnitTree> units;
    try {
      units = task.parse();
      task.analyze();
    } catch (java.io.IOException e) {
      return new Result(List.of(R_COMPILE + "：" + e), 0, 0);
    }
    for (String e : errors) problems.add(R_COMPILE + "：" + e);
    if (!errors.isEmpty()) return new Result(problems, 0, 0);

    Trees trees = Trees.instance(task);
    Elements elements = task.getElements();
    Types types = task.getTypes();
    Map<ExecutableElement, MInfo> methods = new LinkedHashMap<>();
    List<MInfo> bodies = new ArrayList<>();
    Set<VariableElement> usedParams = new HashSet<>();
    List<String> orphans = new ArrayList<>();
    Map<VariableElement, Object> localFns = new HashMap<>();
    for (CompilationUnitTree cu : units) {
      String file = cu.getSourceFile().toUri().getPath().substring(1);
      Collector c = new Collector(cu, file, trees, elements, methods, bodies, usedParams, orphans, localFns);
      c.scan(cu, null);
      c.finish();
    }
    Map<String, List<MInfo>> byName = new HashMap<>();
    for (MInfo m : methods.values()) byName.computeIfAbsent(m.el.getSimpleName().toString(), k -> new ArrayList<>()).add(m);
    for (MInfo m : bodies) m.events.sort(Comparator.comparingLong(e -> e.pos));

    // 加锁点 → 层
    Set<String> usedSites = new HashSet<>();
    Map<Event, Site> sites = new LinkedHashMap<>();
    for (MInfo m : bodies) {
      for (Event e : m.events) {
        if (e.kind != Kind.LOCK) continue;
        sites.put(e, site(m.key, e, reg, problems, usedSites));
      }
    }
    for (String o : orphans) problems.add(R_ENTRY + "：" + o);

    // 入口
    Set<String> usedExtra = new HashSet<>();
    int entries = 0;
    for (MInfo m : methods.values()) {
      if (reg.extraEntries().containsKey(m.key)) {
        m.extra = true;
        usedExtra.add(m.key);
      }
      if (m.entry()) entries++;
    }

    // 沿调用链走：先从事务入口（报错里的"入口"写它），再从其余每个方法（不在事务里，调到 @Transactional / tx.execute 才进事务）
    Walker w = new Walker(methods, byName, elements, types, sites, reg, problems, usedParams, localFns);
    for (MInfo m : methods.values()) if (m.entry()) w.walk(m, null, m.tx || m.extra, Map.of(), new ArrayDeque<>(), m);
    for (MInfo m : methods.values()) if (!m.entry()) w.walk(m, null, false, Map.of(), new ArrayDeque<>(), m);

    for (Map.Entry<Event, Site> s : sites.entrySet()) {
      // 规则 16 的写不要求在事务里（自动提交的单句 UPDATE 语句结束锁就放）
      if (s.getValue().level() >= 0 && !s.getKey().write && !w.reached.contains(s.getKey())) {
        problems.add(R_ENTRY + "：" + s.getValue().where() + " 的加锁读（" + s.getValue().method() + "）走不到任何事务入口");
      }
    }
    for (String k : reg.sites().keySet()) {
      if (!usedSites.contains(k)) problems.add(R_STALE + "：SITES 里的 " + k + " 没有对应的加锁读");
    }
    for (Map.Entry<String, String> k : reg.sites().entrySet()) {
      if (reg.order().stream().noneMatch(l -> l.name().equals(k.getValue()))) problems.add(R_STALE + "：SITES 里 " + k.getKey() + " 的层名「" + k.getValue() + "」不在全局锁顺序里");
    }
    for (String k : reg.extraEntries().keySet()) {
      if (!usedExtra.contains(k)) problems.add(R_STALE + "：EXTRA_ENTRIES 里的 " + k + " 不是生产代码里的方法");
    }
    for (Map.Entry<String, String> k : reg.relock().entrySet()) {
      boolean found = sites.values().stream().anyMatch(x -> x.method().equals(k.getKey()) && x.level() >= 0 && reg.order().get(x.level()).name().equals(k.getValue()));
      if (!found) problems.add(R_STALE + "：RELOCK 里的 " + k.getKey() + " 没有锁「" + k.getValue() + "」这一层的加锁读");
    }
    for (Map.Entry<String, String> k : reg.plainReadOk().entrySet()) {
      if (!w.usedReadOk.contains(k.getKey())) w.plainReads.add(R_READ_OK + "：PLAIN_READ_OK 里的「" + k.getKey() + "」在生产代码里没有这次调用");
      if (k.getValue() == null || k.getValue().isBlank()) w.plainReads.add(R_READ_OK + "：PLAIN_READ_OK 里的「" + k.getKey() + "」没写原因");
    }
    for (Map.Entry<String, String> k : reg.plainReadBaseline().entrySet()) {
      if (!w.usedBaseline.contains(k.getKey())) w.plainReads.add(R_BASELINE + "：存量名单里的「" + k.getKey() + "」已经不再命中，从 PlainReadBaseline 删掉这一条");
      if (!PlainReadBaseline.KINDS.contains(k.getValue())) w.plainReads.add(R_BASELINE + "：存量名单里的「" + k.getKey() + "」原因分类「" + k.getValue() + "」不是 " + PlainReadBaseline.KINDS + " 之一");
    }
    int reads = 0;
    for (MInfo m : bodies) for (Event e : m.events) if (e.kind == Kind.READ) reads++;
    return new Result(problems, sites.size(), entries, w.plainReads, reads, w.snapFirst, w.gapInsert, w.gateFirst);
  }

  /** 一处加锁读属于哪一层；有问题的写进 problems，返回 level = -1 */
  private static Site site(String method, Event e, Registry reg, List<String> problems, Set<String> usedSites) {
    String table = e.fkChild != null ? "customer" : e.write ? writeLockTable(e.sql) : lockedTable(e.sql);
    if (table == null) {
      problems.add(R_PARSE + "：" + e.where + "（" + method + "）：" + e.sql);
      return new Site(method, e.where, e.sql, -1, null);
    }
    List<Integer> idx = new ArrayList<>();
    for (int i = 0; i < reg.order().size(); i++) if (reg.order().get(i).tables().contains(table)) idx.add(i);
    if (idx.isEmpty()) {
      problems.add(R_TABLE + "：" + e.where + "（" + method + "）锁了 " + table + "，全局锁顺序里没有这张表");
      return new Site(method, e.where, e.sql, -1, table);
    }
    if (idx.size() == 1) return new Site(method, e.where, e.sql, idx.get(0), table);
    String lv = reg.sites().get(method);
    if (lv != null) {
      usedSites.add(method);
      for (int i : idx) if (reg.order().get(i).name().equals(lv)) return new Site(method, e.where, e.sql, i, table);
    }
    StringBuilder names = new StringBuilder();
    for (int i : idx) names.append(names.isEmpty() ? "" : "、").append(reg.order().get(i).name());
    problems.add(R_SITE + "：" + e.where + "（" + method + "）锁了 " + table + "，它在全局锁顺序里有 " + names + " 几层，SITES 里没登记这个方法属于哪一层"
        + (lv == null ? "" : "（登记的「" + lv + "」不是锁这张表的层）"));
    return new Site(method, e.where, e.sql, -1, table);
  }

  // ------------------------------------------------------------------ SQL

  /** 规范化空白（不用正则） */
  static String squash(String s) {
    StringBuilder b = new StringBuilder();
    boolean space = false;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (Character.isWhitespace(c)) {
        space = !b.isEmpty();
      } else {
        if (space) b.append(' ');
        space = false;
        b.append(c);
      }
    }
    return b.toString();
  }

  /** 按标识符切词（大写），不用正则 */
  static List<String> words(String s) {
    List<String> out = new ArrayList<>();
    StringBuilder b = new StringBuilder();
    for (int i = 0; i <= s.length(); i++) {
      char c = i < s.length() ? s.charAt(i) : ' ';
      if (Character.isLetterOrDigit(c) || c == '_') {
        b.append(Character.toUpperCase(c));
      } else if (!b.isEmpty()) {
        out.add(b.toString());
        b.setLength(0);
      }
    }
    return out;
  }

  /** 是不是加锁读：词序列里有 FOR UPDATE、FOR SHARE、LOCK IN SHARE MODE */
  static boolean isLock(String s) {
    List<String> w = words(s);
    for (int i = 0; i + 1 < w.size(); i++) {
      if (w.get(i).equals("FOR") && (w.get(i + 1).equals("UPDATE") || w.get(i + 1).equals("SHARE"))) return true;
      if (i + 3 < w.size() && w.get(i).equals("LOCK") && w.get(i + 1).equals("IN") && w.get(i + 2).equals("SHARE") && w.get(i + 3).equals("MODE")) return true;
    }
    return false;
  }

  private static String unquote(String n) {
    return n == null ? null : n.replace("`", "").replace("\"", "");
  }

  /**
   * 加锁读里有没有一致性读的部分（规则 13）：WITH 开头（CTE）；不止一个 SELECT（子查询、派生表、UNION）；
   * 或者 JOIN 了别的表（{@code FOR UPDATE OF t} 只锁 t，JOIN 进来的别的表是一致性读，同样在等锁前定快照）
   */
  static boolean consistentPart(String s) {
    if (s == null) return false;
    List<String> w = words(s);
    if (!w.isEmpty() && w.get(0).equals("WITH")) return true;
    if (w.contains("JOIN")) return true;
    return w.stream().filter("SELECT"::equals).count() > 1;
  }

  /**
   * 改已有行的写语句写的表（小写、去库名）：UPDATE t / DELETE FROM t / REPLACE INTO t；别的（含 INSERT）返回 null（规则 14 只管"选出要改的行"，
   * 新插的行不是从快照里选的）
   */
  static String writtenTable(String sql) {
    List<String> w = words(sql);
    if (w.isEmpty()) return null;
    int i;
    switch (w.get(0)) {
      case "UPDATE" -> i = 1;
      case "REPLACE" -> {
        if (w.size() < 2 || !w.get(1).equals("INTO")) return null;
        i = 2;
      }
      case "DELETE" -> {
        if (w.size() < 2 || !w.get(1).equals("FROM")) return null;
        i = 2;
      }
      default -> {
        return null;
      }
    }
    if (i >= w.size()) return null;
    // 只认紧跟着的表名：拿原文里的那个词（words 已转大写），库名点号前的去掉
    String t = w.get(i);
    if (i + 1 < w.size() && sql.replace("`", "").toUpperCase(Locale.ROOT).contains(t + "." + w.get(i + 1))) t = w.get(i + 1);
    return t.toLowerCase(Locale.ROOT);
  }

  /**
   * 规则 16 的写：UPDATE / DELETE / REPLACE 写的表（{@link #writtenTable}），或 {@code INSERT … ON DUPLICATE KEY UPDATE} 插的表
   * （#177 复审：撞上已有行时改那一行、给它加排他锁，和 UPDATE 一样；普通 INSERT 只插新行，不算）
   */
  static String writeLockTable(String sql) {
    String t = writtenTable(sql);
    return t != null ? t : upsertTable(sql);
  }

  /** {@code INSERT [IGNORE] INTO t … ON DUPLICATE KEY UPDATE …} 插的表（小写、去库名）；别的返回 null */
  static String upsertTable(String sql) {
    List<String> w = words(sql);
    if (w.size() < 3 || !w.get(0).equals("INSERT")) return null;
    int i = 1;
    if (w.get(i).equals("IGNORE")) i++;
    if (i >= w.size() || !w.get(i).equals("INTO")) return null;
    i++;
    if (i >= w.size()) return null;
    boolean odku = false;
    for (int k = i + 1; k + 3 < w.size() && !odku; k++) {
      if (w.get(k).equals("ON") && w.get(k + 1).equals("DUPLICATE") && w.get(k + 2).equals("KEY") && w.get(k + 3).equals("UPDATE")) odku = true;
    }
    if (!odku) return null;
    String t = w.get(i);
    if (i + 1 < w.size() && sql.replace("`", "").toUpperCase(Locale.ROOT).contains(t + "." + w.get(i + 1))) t = w.get(i + 1);
    return t.toLowerCase(Locale.ROOT);
  }

  /** 带状态条件的 UPDATE / DELETE：WHERE 里比较了 status 列（{@code status = ?}、{@code status='PENDING'}）——改不到说明状态已变，调用方按 0 行处理（规则 14 的另一种改法） */
  static boolean conditional(String sql) {
    String u = sql.toUpperCase(Locale.ROOT);
    int w = u.lastIndexOf(" WHERE ");
    return w >= 0 && java.util.regex.Pattern.compile("(^|[^A-Z_])([A-Z_]+\\.)?STATUS\\s*(=|IN\\b)").matcher(u.substring(w)).find();
  }

  /** 是不是查询：第一个词是 SELECT，或者 WITH 开头、里面有 SELECT */
  static boolean isSelect(String s) {
    List<String> w = words(s);
    if (w.isEmpty()) return false;
    return w.get(0).equals("SELECT") || (w.get(0).equals("WITH") && w.contains("SELECT"));
  }

  /** 普通读读到的表（小写、去反引号和库名）：先用 JSqlParser（含 JOIN、子查询），解析不了的按 FROM / JOIN 后面的词认 */
  static Set<String> readTables(String sql) {
    Set<String> out = new java.util.TreeSet<>();
    try {
      net.sf.jsqlparser.statement.Statement st = net.sf.jsqlparser.parser.CCJSqlParserUtil.parse(sql);
      for (String t : new net.sf.jsqlparser.util.TablesNamesFinder<Void>().getTables(st)) {
        String n = unquote(t);
        int dot = n.lastIndexOf('.');
        out.add((dot >= 0 ? n.substring(dot + 1) : n).toLowerCase(Locale.ROOT));
      }
      return out;
    } catch (net.sf.jsqlparser.JSQLParserException | RuntimeException e) {
      out.clear();
    }
    List<String> w = words(sql);
    for (int i = 0; i + 1 < w.size(); i++) {
      if ((w.get(i).equals("FROM") || w.get(i).equals("JOIN")) && !w.get(i + 1).equals("SELECT")) out.add(w.get(i + 1).toLowerCase(Locale.ROOT));
    }
    return out;
  }

  /** 规则 18：插行语句插的表（小写、去库名）：INSERT [IGNORE] INTO t（含 ODKU、INSERT … SELECT）、REPLACE [INTO] t；别的返回 null */
  static String gapInsertTable(String sql) {
    String t = insertTable(sql);
    return t != null ? t : tableAfter(sql, "REPLACE");
  }


  /** 迁移脚本所在目录（相对 crm-app，和 LockOrderTest.MAIN 一样按工作目录） */
  static final java.nio.file.Path MIGRATIONS = java.nio.file.Path.of("src/main/resources/db/migration");

  /**
   * 规则 18：每张表的主键和唯一键（表 → 键名 → 列，小写；主键的键名是 PRIMARY），按版本号顺序读 {@link #MIGRATIONS} 里的
   * CREATE TABLE（PRIMARY KEY / UNIQUE KEY 行）、ALTER TABLE … ADD UNIQUE KEY / DROP INDEX、CREATE UNIQUE INDEX、DROP INDEX … ON。
   * FkCustomerListDbTest 用测试库的 information_schema 核对（解析漏了、迁移写法变了就红）
   */
  static Map<String, Map<String, List<String>>> uniqueKeys() {
    return UniqueKeysHolder.KEYS;
  }

  /** 用到时才读迁移（静态初始化顺序：解析用的正则在下面） */
  private static final class UniqueKeysHolder {
    static final Map<String, Map<String, List<String>>> KEYS = uniqueKeys(MIGRATIONS);
  }

  static Map<String, Map<String, List<String>>> uniqueKeys(java.nio.file.Path dir) {
    Map<String, Map<String, List<String>>> out = new java.util.TreeMap<>();
    if (!java.nio.file.Files.isDirectory(dir)) return out;
    List<java.nio.file.Path> files;
    try (var st = java.nio.file.Files.list(dir)) {
      files = st.filter(f -> f.getFileName().toString().matches("V\\d+.*\\.sql"))
          .sorted(Comparator.comparingInt(f -> Integer.parseInt(f.getFileName().toString().replaceAll("^V(\\d+).*", "$1")))).toList();
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
    for (java.nio.file.Path f : files) {
      String text;
      try {
        text = java.nio.file.Files.readString(f);
      } catch (java.io.IOException e) {
        throw new java.io.UncheckedIOException(e);
      }
      for (String stmt : sqlStatements(text)) uniqueStmt(stmt.replace("`", "").strip().replaceAll("\\s+", " "), out);
    }
    return out;
  }

  /**
   * 迁移脚本切成语句：去掉注释（{@code -- } 到行尾、{@code #} 到行尾、{@code /* … *}{@code /}），按引号外的分号切。
   * 引号里的 {@code --operator}、分号不算（MySQL 的 {@code --} 注释后面要跟空白）
   */
  static List<String> sqlStatements(String text) {
    List<String> out = new ArrayList<>();
    StringBuilder b = new StringBuilder();
    char quote = 0;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (quote != 0) {
        b.append(c);
        if (c == '\\' && i + 1 < text.length()) b.append(text.charAt(++i));
        else if (c == quote) quote = 0;
        continue;
      }
      if (c == '\'' || c == '"' || c == '`') {
        quote = c;
        b.append(c);
      } else if ((c == '-' && text.startsWith("--", i) && (i + 2 >= text.length() || Character.isWhitespace(text.charAt(i + 2)))) || c == '#') {
        while (i < text.length() && text.charAt(i) != '\n') i++;
        b.append('\n');
      } else if (c == '/' && text.startsWith("/*", i)) {
        int end = text.indexOf("*/", i + 2);
        i = end < 0 ? text.length() : end + 1;
        b.append(' ');
      } else if (c == ';') {
        if (!b.toString().isBlank()) out.add(b.toString());
        b.setLength(0);
      } else {
        b.append(c);
      }
    }
    if (!b.toString().isBlank()) out.add(b.toString());
    return out;
  }

  private static final java.util.regex.Pattern CREATE_TABLE = java.util.regex.Pattern.compile("(?i)^CREATE TABLE (?:IF NOT EXISTS )?(\\w+) \\(");
  private static final java.util.regex.Pattern KEY_DEF = java.util.regex.Pattern.compile(
      "(?i)^(?:CONSTRAINT (?:\\w+ )?)?(PRIMARY KEY|UNIQUE(?: KEY| INDEX)?)(?: (\\w+))? ?\\((.*)\\)$");
  private static final java.util.regex.Pattern CREATE_UNIQUE = java.util.regex.Pattern.compile("(?i)^CREATE UNIQUE INDEX (\\w+) ON (\\w+) ?\\((.*)\\)$");
  private static final java.util.regex.Pattern DROP_INDEX = java.util.regex.Pattern.compile("(?i)^DROP INDEX (\\w+) ON (\\w+)$");
  private static final java.util.regex.Pattern ALTER = java.util.regex.Pattern.compile("(?i)^ALTER TABLE (\\w+) (.*)$");

  private static void uniqueStmt(String stmt, Map<String, Map<String, List<String>>> out) {
    var m = CREATE_TABLE.matcher(stmt);
    if (m.find()) {
      String t = m.group(1).toLowerCase(Locale.ROOT);
      int open = m.end() - 1;
      int close = matching(stmt, open);
      Map<String, List<String>> keys = new java.util.TreeMap<>();
      out.put(t, keys);
      for (String def : splitTop(stmt.substring(open + 1, close < 0 ? stmt.length() : close))) {
        String d = def.strip();
        var k = KEY_DEF.matcher(d);
        if (k.matches()) {
          keys.put(k.group(1).equalsIgnoreCase("PRIMARY KEY") ? "PRIMARY" : String.valueOf(k.group(2)).toLowerCase(Locale.ROOT), keyCols(k.group(3)));
          continue;
        }
        // 列定义里的 PRIMARY KEY（id BIGINT … PRIMARY KEY）
        if (d.toUpperCase(Locale.ROOT).matches("^\\w+ .*\\bPRIMARY KEY\\b.*")) keys.put("PRIMARY", List.of(d.split(" ")[0].toLowerCase(Locale.ROOT)));
        else if (d.toUpperCase(Locale.ROOT).matches("^\\w+ .*\\bUNIQUE\\b.*")) keys.put(d.split(" ")[0].toLowerCase(Locale.ROOT), List.of(d.split(" ")[0].toLowerCase(Locale.ROOT)));
      }
      return;
    }
    m = CREATE_UNIQUE.matcher(stmt);
    if (m.matches()) {
      out.computeIfAbsent(m.group(2).toLowerCase(Locale.ROOT), x -> new java.util.TreeMap<>()).put(m.group(1).toLowerCase(Locale.ROOT), keyCols(m.group(3)));
      return;
    }
    m = DROP_INDEX.matcher(stmt);
    if (m.matches()) {
      Map<String, List<String>> keys = out.get(m.group(2).toLowerCase(Locale.ROOT));
      if (keys != null) keys.remove(m.group(1).toLowerCase(Locale.ROOT));
      return;
    }
    m = ALTER.matcher(stmt);
    if (m.matches()) {
      String t = m.group(1).toLowerCase(Locale.ROOT);
      for (String part : splitTop(m.group(2))) {
        String d = part.strip();
        var drop = java.util.regex.Pattern.compile("(?i)^DROP (?:INDEX|KEY) (\\w+)$").matcher(d);
        if (drop.matches()) {
          Map<String, List<String>> keys = out.get(t);
          if (keys != null) keys.remove(drop.group(1).toLowerCase(Locale.ROOT));
          continue;
        }
        if (d.matches("(?i)^DROP PRIMARY KEY$")) {
          Map<String, List<String>> keys = out.get(t);
          if (keys != null) keys.remove("PRIMARY");
          continue;
        }
        if (!d.regionMatches(true, 0, "ADD ", 0, 4)) continue;
        var k = KEY_DEF.matcher(d.substring(4).strip());
        if (k.matches()) out.computeIfAbsent(t, x -> new java.util.TreeMap<>())
            .put(k.group(1).equalsIgnoreCase("PRIMARY KEY") ? "PRIMARY" : String.valueOf(k.group(2)).toLowerCase(Locale.ROOT), keyCols(k.group(3)));
      }
    }
  }

  /** 键的列清单 "a, b(20) DESC" → [a, b] */
  private static List<String> keyCols(String s) {
    List<String> out = new ArrayList<>();
    for (String c : splitTop(s)) out.add(c.strip().split("[ (]")[0].toLowerCase(Locale.ROOT));
    return List.copyOf(out);
  }

  /**
   * 规则 18：这句加锁读的 WHERE 是不是用等值条件（{@code 列 = ?} / 字面量，AND 连起来的顶层条件）覆盖了表 t 的主键或某个唯一键的全部列。
   * 认不出的（解析不了、没有 WHERE、迁移里没有这张表的键）一律按"锁间隙"算（宁可多报）；带任何索引提示的不豁免
   */
  static boolean uniqueEq(String sql, String t) {
    Map<String, List<String>> keys = uniqueKeys().get(t);
    if (keys == null || keys.isEmpty()) return false;
    net.sf.jsqlparser.statement.Statement st;
    try {
      st = net.sf.jsqlparser.parser.CCJSqlParserUtil.parse(sql);
    } catch (net.sf.jsqlparser.JSQLParserException | RuntimeException e) {
      return false;
    }
    // 规则 19：单表 UPDATE / DELETE 也按同样的办法判（改行和加锁读一样，按 WHERE 扫到的范围加 next-key 锁）；多表的一律按锁间隙算
    net.sf.jsqlparser.expression.Expression where;
    List<net.sf.jsqlparser.statement.select.FromItem> items = new ArrayList<>();
    if (st instanceof net.sf.jsqlparser.statement.select.PlainSelect p) {
      where = p.getWhere();
      if (p.getFromItem() != null) items.add(p.getFromItem());
      if (p.getJoins() != null) for (var j : p.getJoins()) items.add(j.getFromItem());
    } else if (st instanceof net.sf.jsqlparser.statement.update.Update u) {
      if ((u.getJoins() != null && !u.getJoins().isEmpty()) || (u.getStartJoins() != null && !u.getStartJoins().isEmpty()) || u.getFromItem() != null) return false;
      where = u.getWhere();
      items.add(u.getTable());
    } else if (st instanceof net.sf.jsqlparser.statement.delete.Delete d) {
      if ((d.getJoins() != null && !d.getJoins().isEmpty()) || (d.getTables() != null && !d.getTables().isEmpty()) || (d.getUsingList() != null && !d.getUsingList().isEmpty())) return false;
      where = d.getWhere();
      items.add(d.getTable());
    } else {
      return false;
    }
    if (where == null) return false;
    // #196 审查 🟡1：只认被锁的表（按表名 / 别名）的列；不带限定的列只在单表查询里认
    Set<String> names = new HashSet<>();
    for (var f : items) {
      // #196 审查 🟡2、复审 🟡A：任何一张表带索引提示（FORCE / USE / IGNORE，按解析结果判，中间夹注释也认得）一律不豁免
      //（FORCE INDEX(二级索引) + 主键等值实测是整个索引 next-key，锁全表；USE / IGNORE 也能让它不走主键）
      if (f instanceof net.sf.jsqlparser.schema.Table tb && tb.getIndexHint() != null) return false;
    }
    for (var f : items) {
      if (f instanceof net.sf.jsqlparser.schema.Table tb && unquote(tb.getName()).equalsIgnoreCase(t)) {
        names.add(unquote(tb.getName()).toLowerCase(Locale.ROOT));
        if (tb.getAlias() != null) names.add(unquote(tb.getAlias().getName()).toLowerCase(Locale.ROOT));
      }
    }
    Set<String> eq = new java.util.TreeSet<>();
    eqColumns(where, eq, names, items.size() == 1);
    if (eq.isEmpty()) return false;
    for (List<String> k : keys.values()) if (eq.containsAll(k)) return true;
    return false;
  }

  /** 加锁读 WHERE 顶层 AND 里"列 = 占位符 / 字面量"的列（小写），只收属于 names（被锁表的名字和别名）的；unqualifiedOk = 单表查询时不带限定的列也算 */
  private static void eqColumns(net.sf.jsqlparser.expression.Expression e, Set<String> out, Set<String> names, boolean unqualifiedOk) {
    if (e instanceof net.sf.jsqlparser.expression.operators.conditional.AndExpression a) {
      eqColumns(a.getLeftExpression(), out, names, unqualifiedOk);
      eqColumns(a.getRightExpression(), out, names, unqualifiedOk);
    } else if (e instanceof net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList<?> pl && pl.size() == 1
        && pl.get(0) instanceof net.sf.jsqlparser.expression.Expression inner) {
      eqColumns(inner, out, names, unqualifiedOk);
    } else if (e instanceof net.sf.jsqlparser.expression.operators.relational.EqualsTo eq) {
      var l = eq.getLeftExpression();
      var r = eq.getRightExpression();
      net.sf.jsqlparser.schema.Column c = l instanceof net.sf.jsqlparser.schema.Column x && constant(r) ? x
          : r instanceof net.sf.jsqlparser.schema.Column x && constant(l) ? x : null;
      if (c == null) return;
      var owner = c.getTable();
      String q = owner == null || owner.getName() == null ? null : unquote(owner.getName()).toLowerCase(Locale.ROOT);
      if (q == null ? unqualifiedOk : names.contains(q)) out.add(unquote(c.getColumnName()).toLowerCase(Locale.ROOT));
    }
  }

  private static boolean constant(net.sf.jsqlparser.expression.Expression e) {
    return e instanceof net.sf.jsqlparser.expression.JdbcParameter || e instanceof net.sf.jsqlparser.expression.JdbcNamedParameter
        || e instanceof net.sf.jsqlparser.expression.StringValue || e instanceof net.sf.jsqlparser.expression.LongValue;
  }

  /** 用 JSqlParser 认这条加锁读锁的是哪张表（小写、去反引号和库名）；认不出返回 null */
  static String lockedTable(String sql) {
    net.sf.jsqlparser.statement.Statement st;
    try {
      st = net.sf.jsqlparser.parser.CCJSqlParserUtil.parse(sql);
    } catch (net.sf.jsqlparser.JSQLParserException | RuntimeException e) {
      return null;
    }
    if (!(st instanceof net.sf.jsqlparser.statement.select.PlainSelect p) || p.getForMode() == null) return null;
    List<net.sf.jsqlparser.schema.Table> tables = new ArrayList<>();
    List<net.sf.jsqlparser.statement.select.FromItem> items = new ArrayList<>();
    if (p.getFromItem() != null) items.add(p.getFromItem());
    if (p.getJoins() != null) for (var j : p.getJoins()) items.add(j.getFromItem());
    for (var f : items) {
      if (!(f instanceof net.sf.jsqlparser.schema.Table t)) return null;
      tables.add(t);
    }
    var of = p.getForUpdateTable();
    if (of == null) return tables.size() == 1 ? unquote(tables.get(0).getName()).toLowerCase(Locale.ROOT) : null;
    if (of.getSchemaName() != null) return null;
    String alias = unquote(of.getName());
    String hit = null;
    for (var t : tables) {
      String name = t.getAlias() == null ? unquote(t.getName()) : unquote(t.getAlias().getName());
      if (name.equalsIgnoreCase(alias)) {
        if (hit != null) return null;
        hit = unquote(t.getName()).toLowerCase(Locale.ROOT);
      }
    }
    return hit;
  }

  // ------------------------------------------------------------------ 收集方法体里的事件

  private static final class Collector extends TreePathScanner<Void, Void> {
    private final CompilationUnitTree cu;
    private final String file;
    private final Trees trees;
    private final Elements elements;
    private final SourcePositions pos;
    private final Map<ExecutableElement, MInfo> methods;
    private final List<MInfo> bodies;
    private final Set<VariableElement> usedParams;
    private final List<String> orphans;
    /** 当前收事件的地方：方法体、lambda 体、循环体（类体里为 NONE） */
    private final Deque<MInfo> cur = new ArrayDeque<>();
    /** 当前所在的方法（类体里为 NONE） */
    private final Deque<MInfo> real = new ArrayDeque<>();
    /** 当前类是不是整个类带 @Transactional */
    private final Deque<Boolean> classTx = new ArrayDeque<>();
    /** 直接作为参数的 lambda（→ 它的体）、方法引用（→ 引用的方法） */
    private final Map<Tree, Object> fnArgs = new HashMap<>();
    /** 指向方法参数的标识符 */
    private final Map<Tree, VariableElement> paramIds = new HashMap<>();
    /** 局部变量 = lambda / 方法引用（{@code Consumer<Long> f = id -> ...;}）：变量 → lambda 体（MInfo）或引用的方法；没被重新赋值、只被直接传参或调用时才留着 */
    private final Map<VariableElement, Object> localFns;
    /** 留不住时（被重新赋值、作为返回值 / 存进字段等别的用法）退回"按定义的位置执行一次"的事件，以及它所在的体 */
    private final Map<VariableElement, Event> fallback = new LinkedHashMap<>();
    private final Map<VariableElement, MInfo> fallbackIn = new HashMap<>();
    private final Set<VariableElement> reassigned = new HashSet<>();
    /** 指向上面那种局部变量的标识符；handled = 直接传参或调抽象方法的用法 */
    private final Map<Tree, VariableElement> localIds = new HashMap<>();
    private final Set<Tree> handled = new HashSet<>();
    /** 调用 → 事件（认同一条调用链用） */
    private final Map<Tree, Event> invEvents = new HashMap<>();

    Collector(CompilationUnitTree cu, String file, Trees trees, Elements elements, Map<ExecutableElement, MInfo> methods, List<MInfo> bodies,
        Set<VariableElement> usedParams, List<String> orphans, Map<VariableElement, Object> localFns) {
      this.localFns = localFns;
      this.cu = cu;
      this.file = file;
      this.trees = trees;
      this.elements = elements;
      this.pos = trees.getSourcePositions();
      this.methods = methods;
      this.bodies = bodies;
      this.usedParams = usedParams;
      this.orphans = orphans;
    }

    private String where(Tree t) {
      return file + ":" + cu.getLineMap().getLineNumber(pos.getStartPosition(cu, t));
    }

    private long end(Tree t) {
      return pos.getEndPosition(cu, t);
    }

    private MInfo method() {
      return cur.peek();
    }

    private boolean inMethod() {
      MInfo m = cur.peek();
      return m != null && m != NONE;
    }

    /** 新开一段体（lambda 体、循环体），属于当前方法 */
    private MInfo body(Tree n, boolean lambda) {
      MInfo r = real.peek();
      MInfo b = new MInfo(r.el, r.key, where(n), lambda);
      bodies.add(b);
      return b;
    }

    @Override
    public Void visitClass(ClassTree node, Void v) {
      Element e = trees.getElement(getCurrentPath());
      cur.push(NONE);
      real.push(NONE);
      classTx.push(e != null && txAnnotation(e) != null);
      try {
        return super.visitClass(node, v);
      } finally {
        cur.pop();
        real.pop();
        classTx.pop();
      }
    }

    @Override
    public Void visitMethod(MethodTree node, Void v) {
      Element e = trees.getElement(getCurrentPath());
      if (!(e instanceof ExecutableElement x)) return super.visitMethod(node, v);
      MInfo m = new MInfo(x, key(elements, x), where(node), false);
      m.tx = txAnnotation(x) != null || (Boolean.TRUE.equals(classTx.peek()) && x.getKind() == ElementKind.METHOD);
      AnnotationMirror txa = txAnnotation(x);
      if (txa == null && m.tx) txa = txAnnotation(x.getEnclosingElement());
      m.requiresNew = requiresNew(txa);
      if (annotation(x, EVENT_LISTENER) && !annotation(x, ASYNC) && !annotation(x.getEnclosingElement(), ASYNC) && !x.getParameters().isEmpty()) {
        m.listens = x.getParameters().get(0).asType();
      }
      methods.put(x, m);
      bodies.add(m);
      cur.push(m);
      real.push(m);
      try {
        return super.visitMethod(node, v);
      } finally {
        cur.pop();
        real.pop();
      }
    }

    // ---------------------------------------------------------------- 循环：体单独收，走两遍

    private MInfo enterLoop(Tree n) {
      MInfo b = body(n, false);
      cur.push(b);
      return b;
    }

    private void leaveLoop(Tree n, MInfo b) {
      cur.pop();
      Event e = new Event(Kind.LOOP, end(n), where(n));
      e.body = b;
      method().events.add(e);
    }

    @Override
    public Void visitForLoop(ForLoopTree n, Void v) {
      if (!inMethod()) return super.visitForLoop(n, v);
      scan(n.getInitializer(), v);
      MInfo b = enterLoop(n);
      try {
        scan(n.getCondition(), v);
        scan(n.getUpdate(), v);
        scan(n.getStatement(), v);
      } finally {
        leaveLoop(n, b);
      }
      return null;
    }

    @Override
    public Void visitEnhancedForLoop(EnhancedForLoopTree n, Void v) {
      if (!inMethod()) return super.visitEnhancedForLoop(n, v);
      scan(n.getExpression(), v);
      MInfo b = enterLoop(n);
      try {
        scan(n.getVariable(), v);
        scan(n.getStatement(), v);
      } finally {
        leaveLoop(n, b);
      }
      return null;
    }

    @Override
    public Void visitWhileLoop(WhileLoopTree n, Void v) {
      if (!inMethod()) return super.visitWhileLoop(n, v);
      MInfo b = enterLoop(n);
      try {
        return super.visitWhileLoop(n, v);
      } finally {
        leaveLoop(n, b);
      }
    }

    @Override
    public Void visitDoWhileLoop(DoWhileLoopTree n, Void v) {
      if (!inMethod()) return super.visitDoWhileLoop(n, v);
      MInfo b = enterLoop(n);
      try {
        return super.visitDoWhileLoop(n, v);
      } finally {
        leaveLoop(n, b);
      }
    }

    // ---------------------------------------------------------------- lambda、方法引用、调用

    /** 这个表达式是不是直接作为某次调用 / new 的参数 */
    private boolean isArg(Tree n) {
      TreePath parent = getCurrentPath().getParentPath();
      Tree p = parent == null ? null : parent.getLeaf();
      List<? extends ExpressionTree> as = p instanceof MethodInvocationTree mi ? mi.getArguments() : p instanceof NewClassTree nc ? nc.getArguments() : List.of();
      for (ExpressionTree a : as) if (a == n) return true;
      return false;
    }

    @Override
    public Void visitLambdaExpression(LambdaExpressionTree n, Void v) {
      if (!inMethod()) return super.visitLambdaExpression(n, v);
      MInfo b = body(n, true);
      cur.push(b);
      try {
        super.visitLambdaExpression(n, v);
      } finally {
        cur.pop();
      }
      Event e = new Event(Kind.INLINE, end(n), where(n));
      e.body = b;
      VariableElement local = localInit(n);
      if (isArg(n)) {
        fnArgs.put(n, b);
      } else if (local != null) {
        localFns.put(local, b);
        fallback.put(local, e);
        fallbackIn.put(local, method());
      } else {
        method().events.add(e);
      }
      return null;
    }

    /** 这个 lambda / 方法引用是不是局部变量的初始值（{@code Consumer<Long> f = ...;}）；是就返回那个变量 */
    private VariableElement localInit(Tree n) {
      TreePath parent = getCurrentPath().getParentPath();
      if (parent == null || !(parent.getLeaf() instanceof VariableTree vt) || vt.getInitializer() != n) return null;
      return trees.getElement(parent) instanceof VariableElement ve && ve.getKind() == ElementKind.LOCAL_VARIABLE ? ve : null;
    }

    /** 一个文件收完：留不住的局部 lambda / 方法引用退回按定义的位置执行一次 */
    void finish() {
      for (Map.Entry<VariableElement, Event> f : fallback.entrySet()) {
        VariableElement ve = f.getKey();
        // 被重新赋值、有别的用法（返回、存进字段、调 default 方法……），或者一次都没用到（保守：照旧当作在定义处执行，免得里面的加锁读变成"走不到入口"）
        boolean escapes = reassigned.contains(ve);
        boolean used = false;
        for (Map.Entry<Tree, VariableElement> id : localIds.entrySet()) {
          if (id.getValue() != ve) continue;
          used = true;
          if (!handled.contains(id.getKey())) escapes = true;
        }
        if (!used) escapes = true;
        if (escapes) {
          localFns.remove(ve);
          fallbackIn.get(ve).events.add(f.getValue());
        }
      }
    }

    @Override
    public Void visitAssignment(com.sun.source.tree.AssignmentTree node, Void v) {
      if (trees.getElement(new TreePath(getCurrentPath(), node.getVariable())) instanceof VariableElement ve && ve.getKind() == ElementKind.LOCAL_VARIABLE) reassigned.add(ve);
      return super.visitAssignment(node, v);
    }

    @Override
    public Void visitMemberReference(MemberReferenceTree node, Void v) {
      Element e = trees.getElement(getCurrentPath());
      VariableElement local = inMethod() && e instanceof ExecutableElement ? localInit(node) : null;
      if (inMethod() && isArg(node) && e instanceof ExecutableElement x) {
        fnArgs.put(node, x);
      } else if (local != null) {
        Event ev = call(node, e, List.of());
        method().events.remove(ev);
        localFns.put(local, e);
        fallback.put(local, ev);
        fallbackIn.put(local, method());
      } else {
        call(node, e, List.of());
      }
      return super.visitMemberReference(node, v);
    }

    @Override
    public Void visitIdentifier(IdentifierTree node, Void v) {
      Element e = trees.getElement(getCurrentPath());
      if (e instanceof VariableElement ve && ve.getKind() == ElementKind.PARAMETER) paramIds.put(node, ve);
      if (e instanceof VariableElement ve && localFns.containsKey(ve) && fallback.containsKey(ve)) localIds.put(node, ve);
      if (e instanceof VariableElement ve && ve.getConstantValue() instanceof String) string(node);
      return super.visitIdentifier(node, v);
    }

    private static ExpressionTree strip(ExpressionTree t) {
      while (t instanceof ParenthesizedTree p) t = p.getExpression();
      return t;
    }

    private Event call(Tree node, Element e, List<? extends ExpressionTree> args) {
      MInfo m = method();
      if (m == NONE || m == null || !(e instanceof ExecutableElement x)) return null;
      Event ev = new Event(Kind.CALL, end(node), where(node));
      ev.target = x;
      List<Object> as = new ArrayList<>();
      for (ExpressionTree a : args) {
        ExpressionTree t = strip(a);
        Object f = fnArgs.get(t);
        if (f == null && paramIds.get(t) != null) {
          f = paramIds.get(t);
          usedParams.add((VariableElement) f);
        }
        if (f == null && localIds.get(t) != null) {
          f = localIds.get(t);
          handled.add(t);
        }
        as.add(f);
      }
      ev.args = as;
      if (e.getEnclosingElement() instanceof TypeElement t) {
        String type = t.getQualifiedName().toString();
        if (TX_TEMPLATES.contains(type) && (x.getSimpleName().contentEquals("execute") || x.getSimpleName().contentEquals("executeWithoutResult"))) {
          ev.txTemplate = true;
          real.peek().template = true;
        }
        if (PUBLISHERS.contains(type) && x.getSimpleName().contentEquals("publishEvent") && !args.isEmpty()) {
          ev.published = trees.getTypeMirror(new TreePath(getCurrentPath(), args.get(0)));
        }
      }
      m.events.add(ev);
      return ev;
    }

    @Override
    public Void visitMethodInvocation(MethodInvocationTree node, Void v) {
      Element e = trees.getElement(getCurrentPath());
      super.visitMethodInvocation(node, v);
      Event self = call(node, e, node.getArguments());
      if (self != null) {
        invEvents.put(node, self);
        // 同一条调用链：a.stream().peek(f).forEach(g) 的 forEach 记下前面的 stream、peek
        if (node.getMethodSelect() instanceof MemberSelectTree ms && invEvents.get(strip(ms.getExpression())) instanceof Event inner) {
          List<Event> ch = new ArrayList<>(inner.chain);
          ch.add(inner);
          self.chain = ch;
          inner.chained = true;
        }
      }
      // 调函数式参数：afterLocked.accept(a)（接口的抽象方法；default 方法看不出调没调它，不算用到，按"被调方法结束的地方"展开）
      if (inMethod() && e instanceof ExecutableElement x && x.getModifiers().contains(Modifier.ABSTRACT) && node.getMethodSelect() instanceof MemberSelectTree ms) {
        ExpressionTree recv = strip(ms.getExpression());
        VariableElement p = paramIds.get(recv);
        if (p != null) usedParams.add(p);
        if (p == null && localIds.get(recv) != null) {
          p = localIds.get(recv);
          handled.add(recv);
        }
        if (p != null) {
          Event ev = new Event(Kind.PARAM, end(node), where(node));
          ev.param = p;
          method().events.add(ev);
        }
      }
      return null;
    }

    @Override
    public Void visitNewClass(NewClassTree node, Void v) {
      Element e = trees.getElement(getCurrentPath());
      super.visitNewClass(node, v);
      call(node, e, node.getArguments());
      return null;
    }

    /** 字符串表达式（字面量、拼接、常量）只在最外层认一次：父节点是 + 的不认 */
    private void string(Tree node) {
      TreePath parent = getCurrentPath().getParentPath();
      Tree p = parent == null ? null : parent.getLeaf();
      if (p instanceof BinaryTree b && b.getKind() == Tree.Kind.PLUS) return;
      if (p instanceof ParenthesizedTree) return;
      String text = eval((ExpressionTree) node);
      if (text == null) return;
      if (!isLock(text)) {
        // 规则 18：插行（先于别的事件记，和语句里的先后一致）
        String inserted = gapInsertTable(text);
        if (inserted != null) {
          MInfo m = method();
          if (m != NONE && m != null) {
            Event ins = new Event(Kind.INSERT, end(node), where(node));
            ins.sql = squash(text);
            ins.tables = Set.of(inserted);
            m.events.add(ins);
          }
        }
        // 规则 17：插带客户外键的行 / 改外键列（外键检查给客户行加共享锁）；先于规则 14 的写事件记，顺序和语句里的先后一致
        String fkTable = fkLockTable(text);
        if (fkTable != null) {
          MInfo m = method();
          if (m != NONE && m != null) {
            Event fk = new Event(Kind.LOCK, end(node), where(node));
            fk.sql = squash(text);
            fk.write = true;
            fk.fkChild = fkTable;
            m.events.add(fk);
          }
        }
        // 写（规则 14）：只认方法里的
        String written = writtenTable(text);
        if (written != null) {
          MInfo m = method();
          if (m == NONE || m == null) return;
          Event ev = new Event(Kind.WRITE, end(node), where(node));
          ev.sql = squash(text);
          ev.tables = Set.of(written);
          m.events.add(ev);
          if (WRITE_LOCKS.containsKey(written)) {
            Event lk = new Event(Kind.LOCK, end(node), where(node));
            lk.sql = ev.sql;
            lk.write = true;
            m.events.add(lk);
          }
          return;
        }
        // 规则 16：WRITE_LOCKS 表的 INSERT … ON DUPLICATE KEY UPDATE（撞上已有行时改它，#177 复审）。不算规则 14 的写（新插的行不是从快照里选的）
        String upserted = upsertTable(text);
        if (upserted != null && WRITE_LOCKS.containsKey(upserted)) {
          MInfo m = method();
          if (m == NONE || m == null) return;
          Event lk = new Event(Kind.LOCK, end(node), where(node));
          lk.sql = squash(text);
          lk.write = true;
          m.events.add(lk);
          return;
        }
        // 普通读：只认方法里的（字段里的常量在用到的地方认）
        Set<String> tables = isSelect(text) ? readTables(text) : Set.of();
        MInfo m = method();
        if (tables.isEmpty() || m == NONE || m == null) return;
        Event ev = new Event(Kind.READ, end(node), where(node));
        ev.sql = squash(text);
        ev.tables = tables;
        m.events.add(ev);
        return;
      }
      String sql = squash(text);
      MInfo m = method();
      if (m == NONE || m == null) {
        // 字段初始值：编译期常量在用到它的地方按常量算，这里不重复；不是常量的看不出在哪儿执行
        if (p instanceof VariableTree vt && trees.getElement(parent) instanceof VariableElement ve && ve.getConstantValue() != null) return;
        orphans.add(where(node) + " 的加锁 SQL 不在任何方法里（放在非常量字段、初始化块里，看不出在哪儿执行）：" + sql);
        return;
      }
      Event ev = new Event(Kind.LOCK, end(node), where(node));
      ev.sql = sql;
      m.events.add(ev);
    }

    @Override
    public Void visitBinary(BinaryTree node, Void v) {
      if (node.getKind() == Tree.Kind.PLUS) string(node);
      return super.visitBinary(node, v);
    }

    @Override
    public Void visitParenthesized(ParenthesizedTree node, Void v) {
      string(node);
      return super.visitParenthesized(node, v);
    }

    @Override
    public Void visitLiteral(LiteralTree node, Void v) {
      if (node.getValue() instanceof String) string(node);
      return super.visitLiteral(node, v);
    }

    @Override
    public Void visitMemberSelect(MemberSelectTree node, Void v) {
      if (trees.getElement(getCurrentPath()) instanceof VariableElement ve && ve.getConstantValue() instanceof String) string(node);
      return super.visitMemberSelect(node, v);
    }

    /** 字符串表达式的值：字面量、+ 拼接、编译期常量照抄，别的（变量、方法调用）记成 ?；不是字符串返回 null */
    private String eval(ExpressionTree t) {
      if (t instanceof LiteralTree l) return l.getValue() == null ? null : String.valueOf(l.getValue());
      if (t instanceof ParenthesizedTree p) return eval(p.getExpression());
      if (t instanceof BinaryTree b && b.getKind() == Tree.Kind.PLUS) {
        String l = eval(b.getLeftOperand());
        String r = eval(b.getRightOperand());
        if (l == null && r == null) return null;
        return (l == null ? " ? " : l) + (r == null ? " ? " : r);
      }
      if (t instanceof IdentifierTree || t instanceof MemberSelectTree) {
        Element e = trees.getElement(TreePath.getPath(cu, t));
        if (e instanceof VariableElement ve && ve.getConstantValue() != null) return String.valueOf(ve.getConstantValue());
      }
      return null;
    }
  }

  /** 类体里（不在方法里）的占位 */
  private static final MInfo NONE = new MInfo(null, "", "", false);

  static String key(Elements elements, ExecutableElement x) {
    TypeElement t = (TypeElement) x.getEnclosingElement();
    return elements.getBinaryName(t) + "#" + x.getSimpleName();
  }

  /** {@code @Transactional}（Spring 或 jakarta）；没有返回 null */
  static AnnotationMirror txAnnotation(Element e) {
    for (AnnotationMirror a : e.getAnnotationMirrors()) {
      Element t = a.getAnnotationType().asElement();
      if (t instanceof TypeElement te && TX_ANNOTATIONS.contains(te.getQualifiedName().toString())) return a;
    }
    return null;
  }

  /** 规则 19：事务注解写了 propagation = REQUIRES_NEW */
  static boolean requiresNew(AnnotationMirror a) {
    if (a == null) return false;
    for (var en : a.getElementValues().entrySet()) {
      if (en.getKey().getSimpleName().contentEquals("propagation") && String.valueOf(en.getValue().getValue()).equals("REQUIRES_NEW")) return true;
    }
    return false;
  }

  /**
   * 规则 19（#203 审查 🟡1）：这句是不是真拿到了闸门行——单表 {@code review_scope_gate}、WHERE 只有主键等值字面量 {@code id = 1}（V62 种的那一行）、
   * FOR UPDATE（不是 FOR SHARE / LOCK IN SHARE MODE：共享锁两边都拿得到，不排队）、不带 SKIP LOCKED（被占着时直接跳过、没锁上）。
   * 别的（占位符 {@code id = ?}、锁不存在的 id、JOIN、子查询、解析不了）一律不算拿了闸门
   */
  static boolean gateRow(String sql) {
    List<String> w = words(sql);
    boolean forUpdate = false;
    for (int i = 0; i + 1 < w.size(); i++) {
      if (w.get(i).equals("SKIP") && w.get(i + 1).equals("LOCKED")) return false;
      if (w.get(i).equals("FOR") && w.get(i + 1).equals("UPDATE")) forUpdate = true;
    }
    if (!forUpdate) return false; // FOR SHARE / LOCK IN SHARE MODE 没有 FOR UPDATE，在这里就不算
    net.sf.jsqlparser.statement.Statement st;
    try {
      st = net.sf.jsqlparser.parser.CCJSqlParserUtil.parse(sql);
    } catch (net.sf.jsqlparser.JSQLParserException | RuntimeException e) {
      return false;
    }
    if (!(st instanceof net.sf.jsqlparser.statement.select.PlainSelect p)) return false;
    if (p.getJoins() != null && !p.getJoins().isEmpty()) return false;
    if (!(p.getFromItem() instanceof net.sf.jsqlparser.schema.Table tb) || tb.getIndexHint() != null) return false;
    String n = unquote(tb.getName()).toLowerCase(Locale.ROOT);
    if (!n.equals(GATE_TABLE)) return false;
    if (!(p.getWhere() instanceof net.sf.jsqlparser.expression.operators.relational.EqualsTo eq)) return false;
    net.sf.jsqlparser.expression.Expression l = eq.getLeftExpression(), r = eq.getRightExpression();
    net.sf.jsqlparser.schema.Column c = l instanceof net.sf.jsqlparser.schema.Column x ? x : r instanceof net.sf.jsqlparser.schema.Column x ? x : null;
    net.sf.jsqlparser.expression.Expression v = c == l ? r : l;
    if (c == null || !(v instanceof net.sf.jsqlparser.expression.LongValue lv) || lv.getValue() != 1L) return false;
    if (!unquote(c.getColumnName()).equalsIgnoreCase("id")) return false;
    var owner = c.getTable();
    if (owner == null || owner.getName() == null) return true;
    String q = unquote(owner.getName()).toLowerCase(Locale.ROOT);
    return q.equals(n) || (tb.getAlias() != null && q.equals(unquote(tb.getAlias().getName()).toLowerCase(Locale.ROOT)));
  }

  /** 直接带着这个注解（不看元注解：@TransactionalEventListener 不算 @EventListener） */
  static boolean annotation(Element e, String type) {
    for (AnnotationMirror a : e.getAnnotationMirrors()) {
      if (a.getAnnotationType().asElement() instanceof TypeElement te && te.getQualifiedName().contentEquals(type)) return true;
    }
    return false;
  }

  // ------------------------------------------------------------------ 沿调用链走

  private static final class Walker {
    final Map<ExecutableElement, MInfo> methods;
    final Map<String, List<MInfo>> byName;
    final Elements elements;
    final Types types;
    final Map<Event, Site> sites;
    final Registry reg;
    final List<String> problems;
    final Set<VariableElement> usedParams;
    final List<MInfo> listeners = new ArrayList<>();
    final Set<Event> reached = new HashSet<>();
    final Map<String, State> memo = new HashMap<>();
    final Set<String> reported = new LinkedHashSet<>();
    final Map<ExecutableElement, List<MInfo>> targets = new HashMap<>();
    final Map<Object, Integer> ids = new IdentityHashMap<>();
    final Map<VariableElement, Object> localFns;
    final TypeMirror mapType;
    /** 当前调用链上每个多实现调用选的实现（{@code 接口或父类=实现类}）：只给 RELOCK 判"同一组分派"用，也进 memo 的键 */
    final List<String> ctx = new ArrayList<>();
    /** 规则 8～11 的结果 */
    final List<String> plainReads = new ArrayList<>();
    /** 规则 15 的违反（键：读定快照的方法 → 加锁的方法，不带行号） */
    final List<String> snapFirst = new ArrayList<>();
    /** 规则 18 的违反（键：加锁的方法（表）→ 插行的方法，不带行号） */
    final List<String> gapInsert = new ArrayList<>();
    /** 规则 19 的违反（键：入口 → 锁 / 改的方法（表），不带行号） */
    final List<String> gateFirst = new ArrayList<>();
    final Set<String> usedReadOk = new HashSet<>();
    final Set<String> usedBaseline = new HashSet<>();
    /** 在 PLAIN_READ_OK 登记的调用里（> 0：普通读不报规则 8～10） */
    int exempt;
    /** 在 lockSubject 实现里（非空：哪个实现，规则 10） */
    String subject;
    /** 在审批处理器（lockSubject 所在的接口）任一方法的实现里（非空：哪个方法，规则 14） */
    String handler;
    /**
     * 当前事务是从审批处理器里才开的（规则 14 不看）：处理器方法自己带 @Transactional、调用方（如 ApprovalCenter#approve，只 requireTx）不带，
     * 检查看不到外层事务、也看不到 lockSubject 锁过的行，报出来全是假的；真实路径从带事务的入口（ApprovalAdminService 等）走，照查
     */
    boolean txInHandler;

    Walker(Map<ExecutableElement, MInfo> methods, Map<String, List<MInfo>> byName, Elements elements, Types types, Map<Event, Site> sites, Registry reg,
        List<String> problems, Set<VariableElement> usedParams, Map<VariableElement, Object> localFns) {
      this.localFns = localFns;
      TypeElement map = elements.getTypeElement("java.util.Map");
      this.mapType = map == null ? null : types.erasure(map.asType());
      this.methods = methods;
      this.byName = byName;
      this.elements = elements;
      this.types = types;
      this.sites = sites;
      this.reg = reg;
      this.problems = problems;
      this.usedParams = usedParams;
      for (MInfo m : methods.values()) if (m.listens != null) listeners.add(m);
    }

    /** 调这个方法可能执行到的生产代码：它本身（有方法体时）+ 生产代码里所有覆盖它的方法 */
    List<MInfo> targets(ExecutableElement t) {
      return targets.computeIfAbsent(t, x -> {
        List<MInfo> out = new ArrayList<>();
        MInfo self = methods.get(x);
        if (self != null) out.add(self);
        for (MInfo m : byName.getOrDefault(x.getSimpleName().toString(), List.of())) {
          if (m.el != x && m.el.getEnclosingElement() instanceof TypeElement te && elements.overrides(m.el, x, te)) out.add(m);
        }
        return out;
      });
    }

    int id(Object o) {
      return ids.computeIfAbsent(o, k -> ids.size() + 1);
    }

    String sig(Map<VariableElement, List<Bound>> env) {
      if (env.isEmpty()) return "";
      List<String> parts = new ArrayList<>();
      for (Map.Entry<VariableElement, List<Bound>> e : env.entrySet()) {
        StringBuilder b = new StringBuilder().append(id(e.getKey())).append('=');
        for (Bound x : e.getValue()) b.append(id(x.fn())).append('{').append(sig(x.env())).append('}');
        parts.add(b.toString());
      }
      parts.sort(null);
      return String.join(",", parts);
    }

    static State max(State a, State b) {
      if (a == null) return b;
      if (b == null) return a;
      State hi = b.level() > a.level() ? b : a;
      Set<String> held = a.held();
      if (!a.held().containsAll(b.held())) {
        Set<String> h = new HashSet<>(a.held());
        h.addAll(b.held());
        held = Set.copyOf(h);
      }
      // 普通读的记录按"哪条分支走到都算"合并（宁可多报）
      String snap = a.snap() != null ? a.snap() : b.snap();
      return new State(hi.level(), hi.where(), held, snap, union(a.locked(), b.locked()), union(a.read(), b.read()));
    }

    static Map<String, String> union(Map<String, String> a, Map<String, String> b) {
      if (a.keySet().containsAll(b.keySet())) return a;
      Map<String, String> m = new HashMap<>(b);
      m.putAll(a);
      return Map.copyOf(m);
    }

    static Map<String, String> plus(Map<String, String> m, Set<String> keys, String where) {
      if (m.keySet().containsAll(keys)) return m;
      Map<String, String> r = new HashMap<>(m);
      for (String k : keys) r.putIfAbsent(k, where);
      return Map.copyOf(r);
    }

    /** 报错里的调用链：入口 → … → 当前方法（相邻相同的合并，最多最后 4 个） */
    static String chain(Deque<MInfo> stack) {
      List<String> keys = new ArrayList<>();
      java.util.Iterator<MInfo> it = stack.descendingIterator();
      while (it.hasNext()) {
        String k = it.next().key;
        if (keys.isEmpty() || !keys.get(keys.size() - 1).equals(k)) keys.add(k);
      }
      List<String> tail = keys.size() > 4 ? keys.subList(keys.size() - 4, keys.size()) : keys;
      return (keys.size() > 4 ? "… → " : "") + String.join(" → ", tail);
    }

    /** 普通读：规则 8（快照定下后才锁的表再普通读）、规则 10（lockSubject 里普通读），记下读过的表和快照 */
    State read(Event e, State s, boolean inTx, Deque<MInfo> stack, MInfo entry) {
      if (!inTx) return s;
      State base = s == null ? new State(-1, null, Set.of()) : s;
      String reader = stack.isEmpty() ? "?" : stack.peek().key;
      String snap = base.snap() != null ? base.snap() : reader + SEP + e.where;
      if (exempt > 0) return new State(base.level(), base.where(), base.held(), snap, base.locked(), base.read());
      if (subject != null) {
        report("规则10 | " + subject + " → 读 " + reader + "（" + String.join("、", e.tables) + "）",
            R_SUBJECT + "：入口 " + entry.key + "（" + entry.where + "），" + subject + " 的调用链（" + chain(stack) + "）在 " + e.where
            + " 用普通读读 " + String.join("、", e.tables) + "：" + e.sql);
      }
      for (String t : e.tables) {
        String lockedAt = find(base.locked(), t);
        if (lockedAt != null) {
          report("规则8 | 锁 " + method(lockedAt) + "（" + t + "）→ 读 " + reader,
              R_SNAPSHOT + "：入口 " + entry.key + "（" + entry.where + "）里快照在 " + at(base.snap()) + " 定下，之后在 " + at(lockedAt) + " 加锁读 " + t
              + "，又在 " + e.where + "（" + chain(stack) + "）普通读 " + t + "：" + e.sql);
        }
      }
      return new State(base.level(), base.where(), base.held(), snap, base.locked(), plus(base.read(), tagged(e.tables), reader + SEP + e.where));
    }

    /**
     * 规则 14：事务里普通读过表 t（快照里的旧数据），之后又写 t，本事务从没锁过 t——用旧快照选出要改的行、决定改成什么
     * （#99 审查 🔴：IB 申请通过普通读选"跟着客户的账号"再改归属段）。只报一次（按 读的方法 → 写的地方）。
     */
    State write(Event e, State s, boolean inTx, Deque<MInfo> stack, MInfo entry) {
      if (inTx) for (String t : e.tables) gateCheck(e, t, s, stack, entry, "改行");
      if (!inTx || s == null) return s;
      if (conditional(e.sql)) {
        // 带状态条件的 UPDATE：改到了 = 行是最新的、而且本事务已经 X 锁住它，之后再写这张表不报（照 FundTxServiceImpl#transitionLocked）。
        // 记成 "!表"：只给规则 14 用，规则 8、9 按表名找不到它（写过的行再普通读读到的是自己写的，不算快照旧行）
        Set<String> marks = new java.util.TreeSet<>();
        for (String t : e.tables) marks.add(COND + t);
        return new State(s.level(), s.where(), s.held(), s.snap(), plus(s.locked(), tagged(marks), method(stack) + SEP + e.where), s.read());
      }
      if (exempt > 0 || handler == null || txInHandler) return s;
      for (String t : e.tables) {
        String readAt = find(s.read(), t);
        if (readAt == null) continue;
        if (find(s.locked(), t) != null || find(s.locked(), COND + t) != null || heldTable(s, t)) continue;
        String key = "规则14|" + method(readAt) + "|" + e.where;
        if (!reported.add(key)) continue;
        problems.add(R_READ_WRITE + "：入口 " + entry.key + "（" + entry.where + "）里在 " + at(readAt) + "（" + method(readAt) + "）普通读 " + t + "，之后在 "
            + e.where + "（" + chain(stack) + "）写 " + t + "，本事务没锁过 " + t + "：" + e.sql);
      }
      return s;
    }

    /** 本事务带状态条件改过的表在 locked 里的前缀（规则 14） */
    static final String COND = "!";
    /** 规则 18：locked 里锁了间隙的表记成 "~表" */
    static final String GAP = "~";

    static String method(Deque<MInfo> stack) {
      return stack.isEmpty() ? "?" : stack.peek().key;
    }

    /** 声明在审批处理器接口（{@link Registry#subjectLockers} 所在的类）上的方法 */
    boolean handlerMethod(String declared) {
      int i = declared.indexOf('#');
      if (i < 0) return false;
      String cls = declared.substring(0, i + 1);
      for (String k : reg.subjectLockers()) if (k.startsWith(cls)) return true;
      return false;
    }

    /** 这张表所在的某一层在本事务里锁过（快照定下之前锁的不进 locked，看 held） */
    boolean heldTable(State s, String t) {
      for (String h : s.held()) {
        int level = Integer.parseInt(h.substring(0, h.indexOf('@')));
        if (level >= 0 && reg.order().get(level).tables().contains(t)) return true;
      }
      return false;
    }

    /** 表名带上当前的分派选择（{@code 表@接口=实现,…}）：另一个实现里锁的 / 读的不算（审批中心对每个处理器各走一遍，互不相干） */
    Set<String> tagged(Set<String> tables) {
      String c = String.join(",", new java.util.TreeSet<>(ctx));
      Set<String> out = new java.util.TreeSet<>();
      for (String t : tables) out.add(t + "@" + c);
      return out;
    }

    /** 记录里这张表、分派选择和现在不冲突的一处（没有返回 null）：记录时选的某个接口的实现，现在选的是另一个实现才算冲突；现在没在选的不算冲突（宁可多报） */
    String find(Map<String, String> m, String table) {
      Map<String, String> now = new HashMap<>();
      for (String c : ctx) {
        int eq = c.indexOf('=');
        now.put(c.substring(0, eq), c.substring(eq + 1));
      }
      String hit = null;
      for (Map.Entry<String, String> x : new java.util.TreeMap<>(m).entrySet()) {
        int at = x.getKey().indexOf('@');
        if (!x.getKey().substring(0, at).equals(table)) continue;
        String tag = x.getKey().substring(at + 1);
        boolean ok = true;
        if (!tag.isEmpty()) {
          for (String c : tag.split(",")) {
            int eq = c.indexOf('=');
            String cur = now.get(c.substring(0, eq));
            if (cur != null && !cur.equals(c.substring(eq + 1))) ok = false;
          }
        }
        if (ok) {
          hit = x.getValue();
          break;
        }
      }
      return hit;
    }

    /** 走一个方法 / lambda 体 / 循环体：in 是进来时锁到的最高层，inTx 是不是在事务里，env 是函数式参数的值 */
    State walk(MInfo m, State in, boolean inTx, Map<VariableElement, List<Bound>> env, Deque<MInfo> stack, MInfo entry) {
      if (stack.contains(m)) return in;
      String mk = id(m) + "@" + (in == null ? "-" : in.key()) + "@" + String.join(",", ctx) + "@" + inTx + "@" + sig(env) + "@" + exempt + "@" + subject + "@" + handler + "@" + txInHandler;
      if (memo.containsKey(mk)) return memo.get(mk);
      stack.push(m);
      State s = in;
      for (Event e : m.events) {
        switch (e.kind) {
          case LOCK -> s = lock(e, s, inTx, stack, entry);
          case CALL -> s = call(e, s, inTx, env, stack, entry);
          case PARAM -> {
            State best = s;
            for (Bound b : resolve(e.param, env)) best = max(best, expand(b, s, inTx, stack, entry));
            s = best;
          }
          case LOOP -> {
            State first = walk(e.body, s, inTx, env, stack, entry);
            s = walk(e.body, first, inTx, env, stack, entry);
          }
          case INLINE -> s = expand(new Bound(e.body, env), s, inTx, stack, entry);
          case READ -> s = read(e, s, inTx, stack, entry);
          case WRITE -> s = write(e, s, inTx, stack, entry);
          case INSERT -> s = insert(e, s, inTx, stack, entry);
        }
      }
      stack.pop();
      memo.put(mk, s);
      return s;
    }

    State lock(Event e, State s, boolean inTx, Deque<MInfo> stack, MInfo entry) {
      // 事务外的加锁读：语句结束锁就放，不计层、不算走到入口
      if (!inTx) return s;
      Site site = sites.get(e);
      if (e.write) return writeLock(e, site, s, entry);
      String t = site != null && site.table() != null ? site.table() : lockedTable(e.sql);
      gateCheck(e, t, s, stack, entry, "加锁读");
      State r = gapMark(e, site, lockRead(e, site, s, stack, entry), stack);
      if (!GATE_TABLE.equals(t) || !gateRow(e.sql)) return r;
      // 规则 19：本事务锁了闸门行（按当前分派选择记，另一个处理器实现里锁的不算；记上是哪一层事务，REQUIRES_NEW 里拿的出来就不算）
      State base = r == null ? new State(-1, null, Set.of()) : r;
      return new State(base.level(), base.where(), base.held(), base.snap(), plus(base.locked(), tagged(Set.of(gateMark(stack))), method(stack) + SEP + e.where), base.read());
    }

    static final java.util.regex.Pattern SELECT_WORD = java.util.regex.Pattern.compile("(?i)\\bSELECT\\b");

    /** 规则 19：locked 里"本事务锁了闸门行"的记号 */
    static final String GATE_MARK = "^" + GATE_TABLE;

    /**
     * 规则 19（#203 审查 🟡1）：闸门记号带上当前这一层事务——调用栈里最里面一个 REQUIRES_NEW 方法（没有就是入口的事务）。
     * REQUIRES_NEW 里拿的闸门行，它提交时就放了，回到外层不算；外层拿的，到 REQUIRES_NEW 里（另一个事务）也不算
     */
    static String gateMark(Deque<MInfo> stack) {
      for (MInfo m : stack) if (m.requiresNew) return GATE_MARK + "#" + m.key.replace('@', '_');
      return GATE_MARK + "#";
    }

    /** 规则 19：对 GATED 里的表锁间隙（加锁读或改行），之前本事务没锁闸门行 → 报 */
    void gateCheck(Event e, String t, State s, Deque<MInfo> stack, MInfo entry, String what) {
      gateCheck(e, e.sql, t, s, stack, entry, what);
    }

    /** sql：判锁不锁间隙用的那一句（INSERT … SELECT 用 SELECT 那一段） */
    void gateCheck(Event e, String sql, String t, State s, Deque<MInfo> stack, MInfo entry, String what) {
      if (t == null || !GATED.contains(t) || uniqueEq(sql, t)) return;
      if (s != null && find(s.locked(), gateMark(stack)) != null) return;
      String key = "规则19 | 入口 " + entry.key + " → " + what + " " + method(stack) + "（" + t + "）";
      if (reported.add(key)) gateFirst.add(R_GATE_FIRST + "：入口 " + entry.key + "（" + entry.where + "）里在 " + e.where + "（" + chain(stack) + "）对 " + t + " " + what
          + "（WHERE 没有用等值条件覆盖主键或唯一键的全部列，会锁间隙），之前本事务没锁 " + GATE_TABLE + "：" + e.sql + "（键：" + key + "）");
    }

    /**
     * 规则 18：这句加锁读锁了间隙（不是主键 / 唯一键全部列的等值条件），记成 "~表"（只给规则 18 用，规则 8、9、14 按表名找不到它），
     * 值是加锁的方法和位置
     */
    State gapMark(Event e, Site site, State s, Deque<MInfo> stack) {
      String t = site != null && site.table() != null ? site.table() : lockedTable(e.sql);
      if (t == null || uniqueEq(e.sql, t)) return s;
      State base = s == null ? new State(-1, null, Set.of()) : s;
      String locker = site != null ? site.method() : method(stack);
      return new State(base.level(), base.where(), base.held(), base.snap(), plus(base.locked(), tagged(Set.of(GAP + t)), locker + SEP + e.where), base.read());
    }

    /** 规则 18：本事务之前对这张表加锁读锁了间隙，现在又往这张表插行 */
    State insert(Event e, State s, boolean inTx, Deque<MInfo> stack, MInfo entry) {
      if (inTx) {
        // 规则 19（#203 审查 🟡1）：INSERT … SELECT（含 REPLACE、VALUES 里的子查询）在可重复读下对读到的行加共享 next-key 锁，读这四张表也算锁间隙
        java.util.regex.Matcher m = SELECT_WORD.matcher(e.sql);
        if (m.find()) {
          String sub = e.sql.substring(m.start());
          for (String t : readTables(sub)) gateCheck(e, sub, t, s, stack, entry, "插入时读");
        }
      }
      if (!inTx || s == null) return s;
      for (String t : e.tables) {
        String at = find(s.locked(), GAP + t);
        if (at == null) continue;
        String key = "规则18 | 锁 " + method(at) + "（" + t + "）→ 插 " + method(stack);
        if (reported.add(key)) gapInsert.add(R_GAP_INSERT + "：入口 " + entry.key + "（" + entry.where + "）里先在 " + at(at) + "（" + method(at) + "）对 " + t
            + " 加锁读（WHERE 没有用等值条件覆盖主键或唯一键的全部列，会锁间隙），之后在 " + e.where + "（" + chain(stack) + "）往 " + t + " 插行：" + e.sql + "（键：" + key + "）");
      }
      return s;
    }

    State lockRead(Event e, Site site, State s, Deque<MInfo> stack, MInfo entry) {
      if (s != null && s.snap() != null) {
        // 规则 15（"RR 快照早于加锁"第 7 次）：快照已由本事务之前的普通读定下（不论哪张表），之后的加锁读一律报
        String locker = site != null ? site.method() : method(stack);
        String key = "规则15 | 读 " + method(s.snap()) + " → 锁 " + locker;
        if (reported.add(key)) snapFirst.add(R_SNAP_FIRST + "：入口 " + entry.key + "（" + entry.where + "）里先在 " + at(s.snap()) + "（" + method(s.snap()) + "）普通读定下快照，之后在 "
            + e.where + "（" + chain(stack) + "）加锁读：" + e.sql + "（键：" + key + "）");
      }
      reached.add(e);
      if ((s == null || (s.snap() == null && s.held().isEmpty())) && consistentPart(e.sql) && reported.add("规则13|" + e.where)) {
        problems.add(R_CTE_FIRST + "：入口 " + entry.key + "（" + entry.where + "）里快照还没定，" + e.where + " 的加锁读带 CTE、子查询或 JOIN：" + e.sql);
      }
      s = trackLock(e, site, s, entry);
      if (site == null || site.level() < 0) return s;
      // RELOCK（Amos 2026-12-18 第 4 批 Q1 A）：登记的加锁点再锁本事务已经锁过的那一层，不报、不改状态。
      // "已经锁过"要在同一组分派选择下：先锁时选的每个实现，现在也选着（出金处理器 lockSubject 锁了钱包，只放过出金处理器自己 onRejected 里的再锁，
      // 别的处理器 onApproved 里第一次锁钱包照报）
      if (s != null && site.level() < s.level() && reg.order().get(site.level()).name().equals(reg.relock().get(site.method())) && heldHere(s, site.level())) {
        return s;
      }
      if (s != null && site.level() < s.level()) {
        String k = s.where() + "|" + site.where();
        if (reported.add(k)) {
          Level hi = reg.order().get(s.level());
          Level lo = reg.order().get(site.level());
          problems.add(R_ORDER + "（" + reg.orderText() + "）：入口 " + entry.key + "（" + entry.where + "）里先锁「" + hi.name() + "」（" + s.where()
              + "），后锁「" + lo.name() + "」" + site.table() + "（" + site.where() + "，" + chain(stack) + "）");
        }
      }
      Set<String> held = new HashSet<>(s == null ? Set.of() : s.held());
      held.add(site.level() + "@" + String.join(",", new java.util.TreeSet<>(ctx)));
      if (s == null) return new State(site.level(), site.where(), Set.copyOf(held));
      return site.level() > s.level() ? s.at(site.level(), site.where(), Set.copyOf(held)) : s.at(s.level(), s.where(), Set.copyOf(held));
    }

    /**
     * 规则 16：WRITE_LOCKS 表的 UPDATE / DELETE。不参加规则 8～15（改行不定快照、改到的就是最新行）；按层参加规则 1，
     * 排在已锁的更高层之后、但本事务已锁过守护层的不报。改完这一层算锁过（之后再锁更低的层照报规则 1）
     */
    State writeLock(Event e, Site site, State s, MInfo entry) {
      reached.add(e);
      if (site == null || site.level() < 0) return s;
      if (e.fkChild != null) {
        // 规则 17：共享锁，不算锁过客户行（之后 FOR UPDATE 客户行是升级，另说），也不抬层
        boolean ok = s == null || s.level() < 0 || site.level() >= s.level() || heldCompatible(s, site.level());
        if (Boolean.getBoolean("lockorder.dump")) DUMP.add(entry.key + " | 插 " + e.fkChild + " | 之前「" + (s == null || s.level() < 0 ? "无" : reg.order().get(s.level()).name()) + "」 | "
            + (ok ? "守住" : "没守住") + " | " + e.where + " | 先锁 " + (s == null ? "" : s.where()) + " | 分派 " + String.join(",", new java.util.TreeSet<>(ctx)));
        if (!ok) {
          String k = "fk|" + s.where() + "|" + e.where;
          if (reported.add(k)) {
            problems.add(R_FK + "：入口 " + entry.key + "（" + entry.where + "）里先锁「" + reg.order().get(s.level()).name() + "」（" + s.where()
                + "），后写 " + e.fkChild + "（" + e.where + "），本事务没先锁「客户行」");
          }
        }
        return s;
      }
      if (Boolean.getBoolean("lockorder.dump")) {
        boolean g = s == null || s.level() < 0 || site.level() >= s.level();
        if (!g) for (int i = 0; i < reg.order().size(); i++) if (WRITE_LOCKS.get(site.table()).contains(reg.order().get(i).name()) && heldCompatible(s, i)) g = true;
        DUMP.add(entry.key + " | 改 " + site.table() + " | 之前「" + (s == null || s.level() < 0 ? "无" : reg.order().get(s.level()).name()) + "」 | " + (g ? "守住" : "没守住") + " | " + e.where);
      }
      if (s != null && site.level() < s.level()) {
        List<String> guard = WRITE_LOCKS.get(site.table());
        boolean guarded = false;
        for (int i = 0; i < reg.order().size(); i++) if (guard.contains(reg.order().get(i).name()) && heldCompatible(s, i)) guarded = true;
        if (!guarded) {
          String k = s.where() + "|" + site.where();
          if (reported.add(k)) {
            problems.add(R_WRITE + "：入口 " + entry.key + "（" + entry.where + "）里先锁「" + reg.order().get(s.level()).name() + "」（" + s.where()
                + "），后改「" + reg.order().get(site.level()).name() + "」" + site.table() + "（" + site.where() + "），本事务没先锁「" + String.join("」或「", guard) + "」");
          }
        }
        Set<String> held = new HashSet<>(s.held());
        held.add(site.level() + "@" + String.join(",", new java.util.TreeSet<>(ctx)));
        return s.at(s.level(), s.where(), Set.copyOf(held));
      }
      Set<String> held = new HashSet<>(s == null ? Set.of() : s.held());
      held.add(site.level() + "@" + String.join(",", new java.util.TreeSet<>(ctx)));
      if (s == null) return new State(site.level(), site.where(), Set.copyOf(held));
      return s.at(site.level(), site.where(), Set.copyOf(held));
    }

    /** 加锁读：规则 9（先普通读过这张表），快照已定的记进"快照后才锁的表" */
    State trackLock(Event e, Site site, State s, MInfo entry) {
      String t = site == null ? null : site.table();
      if (t == null || s == null) return s;
      String readAt = find(s.read(), t);
      if (readAt != null) {
        report("规则9 | 读 " + method(readAt) + " → 锁 " + site.method() + "（" + t + "）",
            R_PEEK + "：入口 " + entry.key + "（" + entry.where + "）里先在 " + at(readAt) + "（" + method(readAt) + "）普通读 " + t + "，后在 " + e.where + "（" + site.method() + "）加锁读 " + t);
      }
      if (s.snap() == null) return s;
      return new State(s.level(), s.where(), s.held(), s.snap(), plus(s.locked(), tagged(Set.of(t)), site.method() + SEP + e.where), s.read());
    }

    /** 记录里的值是"方法 + SEP + 文件:行" */
    static final String SEP = "\u0001";

    static String method(String v) {
      return v.substring(0, v.indexOf(SEP));
    }

    static String at(String v) {
      return v.substring(v.indexOf(SEP) + 1);
    }

    /**
     * 报一条规则 8～10 的违反：键是"规则 + 锁 / 读所在的方法"（不带行号，挪行不影响；也不带入口——调用链按状态记忆，同一段链从哪个入口先走到
     * 才算在哪个入口名下，别处加代码会换入口，键要稳定），在存量名单里的不报、记下用到了；不在的报，报错里带上入口和键。
     */
    void report(String key, String msg) {
      if (!reported.add(key)) return;
      if (reg.plainReadBaseline().containsKey(key)) {
        usedBaseline.add(key);
        return;
      }
      plainReads.add(msg + "（存量名单键：" + key + "）");
    }

    /**
     * 规则 16 的守护层：这一层在本事务里锁过，而且锁的那一刻的分派选择和现在的不冲突（同一个接口现在选的是别的实现才算冲突；
     * 锁的那次调用已经返回、选择不在现在的上下文里的不算冲突——{@code customers.lockForUpdate} 返回后照样锁着）
     */
    boolean heldCompatible(State s, int level) {
      Map<String, String> now = new HashMap<>();
      for (String c : ctx) now.put(c.substring(0, c.indexOf('=')), c);
      for (String h : s.held()) {
        int at = h.indexOf('@');
        if (Integer.parseInt(h.substring(0, at)) != level) continue;
        String c = h.substring(at + 1);
        boolean ok = true;
        if (!c.isEmpty()) for (String one : c.split(",")) {
          String cur = now.get(one.substring(0, one.indexOf('=')));
          if (cur != null && !cur.equals(one)) ok = false;
        }
        if (ok) return true;
      }
      return false;
    }

    /** 这一层在本事务里锁过，而且锁的那一刻的分派选择现在全都还选着 */
    boolean heldHere(State s, int level) {
      Set<String> now = new HashSet<>(ctx);
      for (String h : s.held()) {
        int at = h.indexOf('@');
        if (Integer.parseInt(h.substring(0, at)) != level) continue;
        String c = h.substring(at + 1);
        if (c.isEmpty() || now.containsAll(List.of(c.split(",")))) return true;
      }
      return false;
    }

    /** 调生产代码里的一个方法：不在事务里调带 @Transactional 的 → 新事务（从空状态走，走完锁都放了）；没用到的函数式参数在它结束的地方展开 */
    State enter(MInfo t, State s, boolean inTx, Map<VariableElement, List<Bound>> tenv, Deque<MInfo> stack, MInfo entry) {
      boolean newTx = !inTx && t.tx;
      boolean tx = inTx || t.tx;
      boolean outerTxInHandler = txInHandler;
      if (newTx) txInHandler = handler != null;
      try {
        State r = walk(t, newTx ? null : s, tx, tenv, stack, entry);
        for (Map.Entry<VariableElement, List<Bound>> be : tenv.entrySet()) {
          if (usedParams.contains(be.getKey())) continue;
          State at = r;
          for (Bound b : be.getValue()) r = max(r, expand(b, at, tx, stack, entry));
        }
        return newTx ? s : r;
      } finally {
        txInHandler = outerTxInHandler;
      }
    }

    State expand(Bound b, State s, boolean inTx, Deque<MInfo> stack, MInfo entry) {
      if (b.fn() instanceof MInfo body) return walk(body, s, inTx, b.env(), stack, entry);
      State r = s;
      if (b.fn() instanceof ExecutableElement x) {
        List<MInfo> ts = targets(x);
        for (MInfo t : ts) {
          String choice = ts.size() > 1 ? choice(x, t) : null;
          if (choice != null) ctx.add(choice);
          try {
            r = max(r, enter(t, s, inTx, Map.of(), stack, entry));
          } finally {
            if (choice != null) ctx.remove(ctx.size() - 1);
          }
        }
      }
      return r;
    }

    /** 多实现调用的一个选择：被调方法声明所在的类型 = 这个实现所在的类 */
    static String choice(ExecutableElement declared, MInfo t) {
      String root = declared.getEnclosingElement() instanceof TypeElement te ? te.getQualifiedName().toString() : String.valueOf(declared.getEnclosingElement());
      String impl = t.el.getEnclosingElement() instanceof TypeElement te ? te.getQualifiedName().toString() : String.valueOf(t.el.getEnclosingElement());
      return root + "=" + impl;
    }

    List<Bound> resolve(Object a, Map<VariableElement, List<Bound>> env) {
      if (a instanceof MInfo body) return List.of(new Bound(body, env));
      if (a instanceof ExecutableElement x) return List.of(new Bound(x, Map.of()));
      if (a instanceof VariableElement p && localFns.get(p) instanceof Object f) return resolve(f, env);
      if (a instanceof VariableElement p) return env.getOrDefault(p, List.of());
      return List.of();
    }

    /** 只执行一次（最多一次）的库方法：Optional / OptionalInt / OptionalLong / OptionalDouble 的全部方法、Objects 的全部方法，
     * Map 及其子类型的 computeIfAbsent / computeIfPresent / compute / merge */
    boolean once(ExecutableElement x) {
      if (!(x.getEnclosingElement() instanceof TypeElement t)) return false;
      if (ONCE_TYPES.contains(t.getQualifiedName().toString())) return true;
      return ONCE_MAP_METHODS.contains(x.getSimpleName().toString()) && mapType != null && types.isSubtype(types.erasure(t.asType()), mapType);
    }

    State call(Event e, State s, boolean inTx, Map<VariableElement, List<Bound>> env, Deque<MInfo> stack, MInfo entry) {
      State best = s;
      List<MInfo> ts = targets(e.target);
      for (MInfo t : ts) {
        // 实参里的 lambda / 方法引用 / 函数式参数 → 被调方法对应参数的值
        Map<VariableElement, List<Bound>> tenv = new LinkedHashMap<>();
        List<? extends VariableElement> params = t.el.getParameters();
        for (int i = 0; i < e.args.size(); i++) {
          if (e.args.get(i) == null || params.isEmpty()) continue;
          VariableElement p = i < params.size() ? params.get(i) : t.el.isVarArgs() ? params.get(params.size() - 1) : null;
          if (p == null) continue;
          List<Bound> bs = resolve(e.args.get(i), env);
          if (!bs.isEmpty()) tenv.computeIfAbsent(p, k -> new ArrayList<>()).addAll(bs);
        }
        String choice = ts.size() > 1 ? choice(e.target, t) : null;
        if (choice != null) ctx.add(choice);
        String caller = stack.isEmpty() ? "" : stack.peek().key;
        String declared = key(elements, e.target);
        String ok = null;
        for (String k : List.of(caller + " → " + declared, caller + " → " + t.key)) if (reg.plainReadOk().containsKey(k)) ok = k;
        if (ok != null) {
          usedReadOk.add(ok);
          exempt++;
        }
        String outer = subject;
        if (subject == null && reg.subjectLockers().contains(declared)) subject = t.key;
        String outerHandler = handler;
        if (handler == null && handlerMethod(declared)) handler = t.key;
        try {
          best = max(best, enter(t, s, inTx, tenv, stack, entry));
        } finally {
          if (choice != null) ctx.remove(ctx.size() - 1);
          if (ok != null) exempt--;
          subject = outer;
          handler = outerHandler;
        }
      }
      if (ts.isEmpty() && e.txTemplate) {
        // TransactionTemplate：只执行一次；外面没有事务 → 新事务（从空状态走、走完锁都放了），有 → 并进外层
        List<Bound> fns = new ArrayList<>();
        for (Object a : e.args) if (a != null) fns.addAll(resolve(a, env));
        if (!fns.isEmpty()) {
          State start = inTx ? s : null;
          State r = start;
          for (Bound b : fns) r = max(r, expand(b, start, true, stack, entry));
          best = inTx ? max(best, r) : s;
        }
      } else if (!e.chained) {
        // 交给库方法的 lambda / 方法引用：在这次调用的地方执行。同一条调用链（a.stream().peek(f).forEach(g)）上每一段库方法的
        // lambda / 方法引用合成一个循环体（按段的先后），运行时按元素交错执行；链上有一段可能调多次就走两遍，全是只执行一次的库方法（ONCE）走一遍
        List<Event> segs = new ArrayList<>(e.chain);
        segs.add(e);
        List<List<Bound>> body = new ArrayList<>();
        boolean once = true;
        for (Event g : segs) {
          if (g.txTemplate || !targets(g.target).isEmpty()) continue;
          List<Bound> fns = new ArrayList<>();
          for (Object a : g.args) if (a != null) fns.addAll(resolve(a, env));
          if (fns.isEmpty()) continue;
          body.add(fns);
          if (!once(g.target)) once = false;
        }
        if (!body.isEmpty()) {
          State r = s;
          for (int pass = 0; pass < (once ? 1 : 2); pass++) {
            for (List<Bound> fns : body) {
              State next = r;
              for (Bound b : fns) next = max(next, expand(b, r, inTx, stack, entry));
              r = next;
            }
          }
          best = max(best, r);
        }
      }
      if (e.published != null) {
        // 同步 @EventListener：在发布的地方执行，带着发布方持有的锁
        TypeMirror ev = types.erasure(e.published);
        for (MInfo l : listeners) {
          TypeMirror lt = types.erasure(l.listens);
          if (types.isAssignable(ev, lt) || types.isAssignable(lt, ev)) best = max(best, enter(l, s, inTx, Map.of(), stack, entry));
        }
      }
      return best;
    }
  }
}
