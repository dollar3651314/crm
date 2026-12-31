package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.asm.ClassReader;
import org.springframework.asm.ClassVisitor;
import org.springframework.asm.FieldVisitor;
import org.springframework.asm.Handle;
import org.springframework.asm.MethodVisitor;
import org.springframework.asm.SpringAsmInfo;
import org.springframework.asm.Type;

/**
 * B152：段 / 版本只能经生效时刻函数写（技术方案 10.3 末尾"代码里所有段 / 版本只能经过同一个生效时刻函数写，ArchUnit 检查"；10.5"每个入口都用这一个函数"）。
 * 管返佣、IB 两个模块（{@code app.crm.rebate..}、{@code app.crm.ib..}，第 5 批 B5-1 外包写的地方），crm-effective-time-scope（主会话 12-31）起加上销售、客户两个模块
 * （{@code app.crm.sales..}、{@code app.crm.customer..}：销售分配段 {@code SalesRepo}、改销售 / 离职交接 {@code customer.internal.SalesAssignService}）。读字节码（同 {@link EmailClaimRuleTest} 的 SQL 规则），
 * 按<b>顶层类</b>算（内部类、匿名类、lambda 都算进外层类）：
 * <ol>
 *   <li><b>写段的类</b>：有一条 INSERT / UPDATE / REPLACE 的 SQL 常量提到 {@code effective_from*} / {@code effective_to*}（3.5 的 7 种段 / 版本统一这两组列），
 *       或者用到了 {@code EffectiveTime}（含 {@code EffectiveTime.Stamp}，字段、参数、返回值、调用都算）。</li>
 *   <li><b>传时间给写段的类</b>：调了写段的类的方法、参数里有时间类型（{@code Instant}、{@code LocalDateTime}、{@code LocalDate}、{@code OffsetDateTime}、
 *       {@code ZonedDateTime}、{@code java.util.Date}、{@code java.sql.Timestamp}）的，也算写段的类（一直传到不再变多）——
 *       堵"服务层自己取了现在，交给仓库去写段"。读方法也算（按时刻查段时，"现在"用 {@code EffectiveTime.mt5Now()}，不自己取）。</li>
 *   <li>写段的类<b>不许自己取时间</b>：不许调 {@code Clock} / {@code InstantSource} 的任何方法、{@code java.time.*.now(…)}、
 *       {@code System.currentTimeMillis / nanoTime}、{@code ClockConfig}、{@code Calendar.getInstance}、{@code new Date()}（方法引用 {@code Instant::now} 也算），
 *       不许有 {@code Clock} 类型的字段 / 参数；写段的 SQL 里不许用 {@code NOW()}、{@code CURRENT_TIMESTAMP}、{@code UTC_TIMESTAMP}、{@code SYSDATE} 之类数据库时钟。
 *       生效时刻只能从 {@code EffectiveTime.forReview()} / {@code forGroupChange()} 拿，记录时刻用它给的 {@code Stamp.crmAtUtc()}。</li>
 * </ol>
 * 例外登记在 {@link #ALLOWED}（现在是空的；要加先找研发经理，{@code arch/} 在外包禁区里）。
 * <p><b>当前（第 5 批派工前）是空过</b>：这两个模块只有 IB 推广码（{@code PromoRepo} 用时钟算推广链接 30 天过期，不写段，所以不算写段的类）和两个
 * {@code package-info}，一个写段的类都没有；{@link #生产代码} 另核扫描范围确实扫到了 {@code PromoRepo}（不是因为一个类都没扫到才通过）。
 * B5-1 写进来的方案版本、应用到 IB、IB 申请批准等一落地就受管。
 * <p><b>看不到的</b>（靠审查）：SQL 在运行时拼出来（{@code "UPDATE " + table}、StringBuilder）、从配置读；时间从这两个模块以外的帮手类拿（帮手类里取 {@code Instant.now()}
 * 再返回）；用 {@code EffectiveTime.mt5Now()}（按钮灰不灰用的估计值，不取整、不判夏令时、不登记提交前检查）当生效时刻写进段——它是公开方法、读"现在生效的段"要用，
 * 这里不拦；参数是 {@code long} 毫秒、{@code String} 之类非时间类型时第 2 条传不过去。
 */
class EffectiveTimeOnlyTest {
  /** 被管的包（字节码内部名前缀） */
  static final List<String> SCOPE = List.of("app/crm/rebate/", "app/crm/ib/", "app/crm/sales/", "app/crm/customer/");

  /** 例外（顶层类全名 → 为什么可以自己取时间）；现在没有 */
  static final Map<String, String> ALLOWED = Map.of();

  static final String EFFECTIVE_TIME = "app/crm/common/time/EffectiveTime";
  static final Pattern SEGMENT_WRITE = Pattern.compile("(?is)\\b(insert|update|replace)\\b.*\\beffective_(from|to)");
  static final Pattern SQL_CLOCK = Pattern.compile(
      "(?i)\\b(now|current_timestamp|current_date|current_time|utc_timestamp|utc_date|utc_time|sysdate|localtime|localtimestamp|curdate|curtime|unix_timestamp)\\b");
  static final Set<String> TIME_TYPES = Set.of("java/time/Instant", "java/time/LocalDateTime", "java/time/LocalDate", "java/time/OffsetDateTime",
      "java/time/ZonedDateTime", "java/util/Date", "java/sql/Timestamp");

  /** 一个顶层类（连同它的内部类、匿名类、lambda）里看到的 */
  static final class Info {
    final List<String> segmentSql = new ArrayList<>();
    boolean usesEffectiveTime;
    final Set<String> timeAccess = new LinkedHashSet<>();
    /** 调别的类的方法、参数里有时间类型：被调的顶层类 */
    final Set<String> passesTimeTo = new TreeSet<>();
  }

  static String topLevel(String internalName) {
    int d = internalName.indexOf('$');
    return d < 0 ? internalName : internalName.substring(0, d);
  }

  /** 是不是自己取时间（调用、方法引用都用这一个判断）；是就返回怎么取的 */
  static String timeCall(String owner, String name, String desc) {
    if (owner.equals("java/time/Clock") || owner.equals("java/time/InstantSource")) return owner.replace('/', '.') + "." + name;
    if (owner.startsWith("java/time/") && name.equals("now")) return owner.replace('/', '.') + ".now";
    if (owner.equals("java/lang/System") && (name.equals("currentTimeMillis") || name.equals("nanoTime"))) return "System." + name;
    if (owner.equals("app/crm/common/time/ClockConfig")) return "ClockConfig." + name;
    if (owner.equals("java/util/Calendar") && name.equals("getInstance")) return "Calendar.getInstance";
    if (owner.equals("java/util/Date") && name.equals("<init>") && desc.equals("()V")) return "new Date()";
    return null;
  }

  static boolean mentionsClockType(String desc) {
    return desc != null && (desc.contains("Ljava/time/Clock;") || desc.contains("Ljava/time/InstantSource;"));
  }

  static boolean mentionsEffectiveTime(String desc) {
    return desc != null && desc.contains("L" + EFFECTIVE_TIME);
  }

  static boolean hasTimeParam(String desc) {
    for (Type t : Type.getArgumentTypes(desc)) {
      if (t.getSort() == Type.OBJECT && TIME_TYPES.contains(t.getInternalName())) return true;
    }
    return false;
  }

  static void scanClass(byte[] bytes, Map<String, Info> out, List<String> scope) {
    ClassReader r = new ClassReader(bytes);
    String name = r.getClassName();
    if (scope.stream().noneMatch(name::startsWith)) return;
    Info info = out.computeIfAbsent(topLevel(name), k -> new Info());
    r.accept(new ClassVisitor(SpringAsmInfo.ASM_VERSION) {
      @Override
      public FieldVisitor visitField(int access, String n, String desc, String sig, Object value) {
        if (mentionsClockType(desc) || mentionsClockType(sig)) info.timeAccess.add("Clock 类型的字段 " + n);
        if (mentionsEffectiveTime(desc) || mentionsEffectiveTime(sig)) info.usesEffectiveTime = true;
        if (value instanceof String s) sql(s);
        return null;
      }

      void sql(String s) {
        if (!SEGMENT_WRITE.matcher(s).find()) return;
        info.segmentSql.add(s.strip());
        var m = SQL_CLOCK.matcher(s);
        if (m.find()) info.timeAccess.add("写段的 SQL 用了数据库时钟 " + m.group(1) + "：" + s.strip());
      }

      void call(String owner, String n, String desc) {
        String how = timeCall(owner, n, desc);
        if (how != null) info.timeAccess.add(how);
        if (owner.startsWith(EFFECTIVE_TIME) || mentionsEffectiveTime(desc)) info.usesEffectiveTime = true;
        if (desc.startsWith("(") && hasTimeParam(desc) && !topLevel(owner).equals(topLevel(name))) info.passesTimeTo.add(topLevel(owner));
      }

      @Override
      public MethodVisitor visitMethod(int access, String n, String desc, String sig, String[] ex) {
        if (mentionsClockType(desc) || mentionsClockType(sig)) info.timeAccess.add("Clock 类型的参数 / 返回值（" + n + "）");
        if (mentionsEffectiveTime(desc) || mentionsEffectiveTime(sig)) info.usesEffectiveTime = true;
        return new MethodVisitor(SpringAsmInfo.ASM_VERSION) {
          @Override
          public void visitLdcInsn(Object v) {
            if (v instanceof String s) sql(s);
          }

          @Override
          public void visitMethodInsn(int op, String owner, String mn, String md, boolean itf) {
            call(owner, mn, md);
          }

          @Override
          public void visitFieldInsn(int op, String owner, String fn, String fd) {
            if (owner.startsWith(EFFECTIVE_TIME) || mentionsEffectiveTime(fd)) info.usesEffectiveTime = true;
            if (mentionsClockType(fd)) info.timeAccess.add("用了 Clock 类型的字段 " + fn);
          }

          @Override
          public void visitTypeInsn(int op, String type) {
            if (type.startsWith(EFFECTIVE_TIME)) info.usesEffectiveTime = true;
          }

          @Override
          public void visitLocalVariable(String ln, String ld, String ls, org.springframework.asm.Label a, org.springframework.asm.Label b, int i) {
            if (mentionsEffectiveTime(ld)) info.usesEffectiveTime = true;
          }

          @Override
          public void visitInvokeDynamicInsn(String in, String id, Handle bsm, Object... args) {
            for (Object a : args) {
              if (a instanceof Handle h) call(h.getOwner(), h.getName(), h.getDesc());
              if (a instanceof String s) sql(s); // 字符串拼接（StringConcatFactory）的常量部分
            }
          }
        };
      }
    }, 0);
  }

  record Result(Map<String, Info> scanned, Set<String> segmentClasses, List<String> violations) {}

  static Result check(Path root, List<String> scope, Map<String, String> allowed) throws IOException {
    Map<String, Info> infos = new TreeMap<>();
    try (Stream<Path> s = Files.walk(root)) {
      for (Path p : s.filter(x -> x.toString().endsWith(".class")).sorted().toList()) scanClass(Files.readAllBytes(p), infos, scope);
    }
    // 第 1 条
    Set<String> seg = new TreeSet<>();
    infos.forEach((c, i) -> {
      if (!i.segmentSql.isEmpty() || i.usesEffectiveTime) seg.add(c);
    });
    // 第 2 条：一直传到不再变多
    boolean grew = true;
    while (grew) {
      grew = false;
      for (var e : infos.entrySet()) {
        if (!seg.contains(e.getKey()) && e.getValue().passesTimeTo.stream().anyMatch(seg::contains)) grew |= seg.add(e.getKey());
      }
    }
    // 第 3 条
    List<String> out = new ArrayList<>();
    for (String c : seg) {
      Info i = infos.get(c);
      String cls = c.replace('/', '.');
      if (allowed.containsKey(cls) || i.timeAccess.isEmpty()) continue;
      String why = !i.segmentSql.isEmpty() ? "写段 / 版本（SQL 写 effective_from / effective_to）"
          : i.usesEffectiveTime ? "用到 EffectiveTime（取生效时刻）" : "把时间传给写段的类 " + i.passesTimeTo.stream().filter(seg::contains).map(x -> x.replace('/', '.')).toList();
      out.add(cls + "：" + why + "，却自己取时间 " + i.timeAccess
          + "——段 / 版本的起止只能经生效时刻函数 EffectiveTime.forReview() / forGroupChange() 取（技术方案 10.3、10.5，B152）");
    }
    return new Result(infos, seg, out);
  }

  static Path classesRoot(Class<?> c) throws Exception {
    return Path.of(c.getProtectionDomain().getCodeSource().getLocation().toURI());
  }

  // ---------------------------------------------------------------- 用例

  @Test
  @DisplayName("B152（10.3）：返佣 / IB / 销售 / 客户模块里写段 / 版本的类不自己取时间，只经生效时刻函数")
  void 生产代码() throws Exception {
    Result r = check(classesRoot(app.crm.common.time.EffectiveTime.class), SCOPE, ALLOWED);
    assertThat(r.violations()).isEmpty();
    assertThat(r.scanned().keySet()).as("扫描范围真的扫到了这两个模块的类（不是一个都没扫到才通过）").contains("app/crm/ib/internal/PromoRepo");
    // crm-effective-time-scope：销售、客户模块也扫到了，写销售分配段的两个类确实被认成写段的类（不是因为认不出才通过）
    assertThat(r.scanned().keySet()).contains("app/crm/sales/internal/SalesRepo", "app/crm/customer/internal/SalesAssignService",
        "app/crm/customer/internal/CustomerProfileService");
    assertThat(r.segmentClasses()).contains("app/crm/sales/internal/SalesRepo", "app/crm/customer/internal/SalesAssignService");
    assertThat(ALLOWED.keySet()).as("例外名单里的类都还在（名单不过期）").allMatch(c -> r.scanned().containsKey(c.replace('.', '/')));
  }

  @Test
  @DisplayName("B152 反例：写段的类自己取时间（now、Clock 调用、Clock 字段、System、ClockConfig、Date、方法引用、lambda、内部类、SQL 的 NOW()）、服务层取了现在传给写段的仓库都拦；经 EffectiveTime 取的、不写段的类用时钟都放过")
  void 反例() throws Exception {
    Path root = classesRoot(archfixture.effectivetime.SegmentRepo.class);
    Result r = check(root, List.of("archfixture/effectivetime/"), Map.of());
    List<String> names = r.violations().stream().map(x -> x.substring("archfixture.effectivetime.".length(), x.indexOf('：'))).toList();
    assertThat(names).containsExactlyInAnyOrder("NowInSegmentRepo", "ClockInReviewService", "MillisInSegmentRepo", "SqlNowRepo", "ClockConfigRepo",
        "MethodRefRepo", "LambdaRepo", "NestedRepo", "DateRepo", "PassesNowService", "PassesNowService2", "ClockFieldRepo");
    assertThat(r.segmentClasses()).as("不写段、只用时钟的类不算写段的类").doesNotContain("archfixture/effectivetime/PromoLike")
        .as("经 EffectiveTime 取、再交给仓库的算写段的类（但不违规）").contains("archfixture/effectivetime/GoodReviewService", "archfixture/effectivetime/SegmentRepo", "archfixture/effectivetime/PassesThrough");
  }

  @Test
  @DisplayName("B152：例外名单里的类放过")
  void 例外() throws Exception {
    Path root = classesRoot(archfixture.effectivetime.SegmentRepo.class);
    Result r = check(root, List.of("archfixture/effectivetime/"), Map.of("archfixture.effectivetime.DateRepo", "测试"));
    assertThat(r.violations()).noneMatch(x -> x.startsWith("archfixture.effectivetime.DateRepo：")).hasSize(11);
  }

  @Test
  @DisplayName("B152：哪些 SQL 算写段")
  void 判写段() {
    assertThat(SEGMENT_WRITE.matcher("UPDATE ib_plan_binding SET effective_to_mt5_utc = ? WHERE id = ?").find()).isTrue();
    assertThat(SEGMENT_WRITE.matcher("insert into plan_version (plan_id, effective_from_mt5_utc, effective_from_server) values (?, ?, ?)").find()).isTrue();
    assertThat(SEGMENT_WRITE.matcher("SELECT * FROM ib_plan_binding WHERE effective_from_mt5_utc <= ?").find()).as("只读不算").isFalse();
    assertThat(SEGMENT_WRITE.matcher("UPDATE promo_link SET expires_at = ? WHERE token = ?").find()).as("不碰段的列不算").isFalse();
    assertThat(SQL_CLOCK.matcher("INSERT INTO x (a, effective_from_mt5_utc) VALUES (?, UTC_TIMESTAMP())").find()).isTrue();
    assertThat(SQL_CLOCK.matcher("UPDATE x SET effective_to_mt5_utc = ? WHERE effective_to_mt5_utc IS NULL").find()).isFalse();
  }
}
