package app.crm.customer.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.net.URI;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.random.RandomGenerator;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 客户号的随机源只许是 SecureRandom（PR #31 审查 🟡4：把生成器换成 java.util.Random，原来所有测试仍是绿的；B1 核对 🟡6、🟢 再收紧）。
 * <ol>
 *   <li>源码（Java 解析器读，注释和字符串不算）：customer 包（main）里不许出现 {@code Random}、{@code ThreadLocalRandom}、{@code SplittableRandom}
 *       这几个类名（不管有没有包名前缀）、{@code Math.random}、{@code RandomGenerator.getDefault / of}、{@code RandomGeneratorFactory}；
 *       B1 起还不许：调 {@code setSeed}；自己实现或匿名实现随机源（类名带 Random 的类型被 extends / implements、{@code new …Random…() { … }}）；
 *       {@code generate(…)} 的参数不是本文件里声明成 SecureRandom 的字段（lambda、方法引用、局部变量都算）；</li>
 *   <li>反射：{@link CustomerNoGenerator} 里凡是能当随机源的字段（类型是 {@link RandomGenerator} 或 {@link Random} 的子类型）声明类型必须是
 *       {@link SecureRandom}、值的类<b>就是</b> SecureRandom（不是子类）、{@code getAlgorithm()} 不是 SHA1PRNG（B1 核对 🟡6），而且至少有一个；</li>
 *   <li>整个 main 代码里不许调 {@code overrideForTest}（B1 核对 🟢：测试用的替换入口不能被生产代码用上）。</li>
 * </ol>
 * 实测（B1，本机 maven:3.9.11-eclipse-temurin-25，Linux）：{@code new SecureRandom().getAlgorithm()} 是 NativePRNG。
 * 拦不了（靠审查）：别的包里造好 Random 再传进 customer 包；反射 / 方法句柄拼出来的类名；{@code SecureRandom.getInstance("某个别的弱算法")}
 * （JDK 自带的除 SHA1PRNG 外都是系统熵源或 DRBG）。
 */
class CustomerNoRandomSourceTest {
  static final Path CUSTOMER_MAIN = Path.of("src/main/java/app/crm/customer");
  /** 这些类名（不管带不带包名）出现在代码里就算 */
  static final Set<String> WEAK_TYPES = Set.of("Random", "ThreadLocalRandom", "SplittableRandom", "RandomGeneratorFactory");

  /**
   * 一个源文件里的弱随机源（行号：写法）。用 Java 解析器（JavacTask.parse，ParserFirstTest 的要求）：注释、字符串天然不算，
   * import 和全名是 MemberSelect、裸写的类名是 Identifier。
   */
  static List<String> weakRandom(String src) throws IOException {
    JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
    JavaFileObject obj = new SimpleJavaFileObject(URI.create("string:///X.java"), JavaFileObject.Kind.SOURCE) {
      @Override
      public CharSequence getCharContent(boolean ignoreEncodingErrors) {
        return src;
      }
    };
    JavacTask task = (JavacTask) jc.getTask(null, null, d -> {}, List.of("-proc:none"), null, List.of(obj));
    SourcePositions pos = Trees.instance(task).getSourcePositions();
    List<String> out = new ArrayList<>();
    for (CompilationUnitTree u : task.parse()) {
      // 本文件里声明成 SecureRandom 的字段名
      Set<String> secureFields = new java.util.HashSet<>();
      new TreeScanner<Void, Void>() {
        @Override
        public Void visitClass(com.sun.source.tree.ClassTree c, Void v) {
          for (Tree m : c.getMembers()) {
            if (m instanceof com.sun.source.tree.VariableTree f && (f.getType().toString().equals("SecureRandom")
                || f.getType().toString().equals("java.security.SecureRandom"))) secureFields.add(f.getName().toString());
          }
          return super.visitClass(c, v);
        }
      }.scan(u, null);
      new TreeScanner<Void, Void>() {
        void hit(Tree t) {
          out.add(u.getLineMap().getLineNumber(pos.getStartPosition(u, t)) + "：" + t);
        }

        @Override
        public Void visitIdentifier(IdentifierTree id, Void v) {
          if (WEAK_TYPES.contains(id.getName().toString()) || id.getName().contentEquals("setSeed")) hit(id);
          return null;
        }

        /** 自己实现：extends / implements 一个类名带 Random 的类型（RandomGenerator、SecureRandom、SecureRandomSpi……） */
        @Override
        public Void visitClass(com.sun.source.tree.ClassTree c, Void v) {
          List<Tree> supers = new ArrayList<>(c.getImplementsClause());
          if (c.getExtendsClause() != null) supers.add(c.getExtendsClause());
          for (Tree t : supers) if (simpleName(t).contains("Random")) hit(t);
          return super.visitClass(c, v);
        }

        /** 匿名实现：new …Random…() { … } */
        @Override
        public Void visitNewClass(com.sun.source.tree.NewClassTree n, Void v) {
          if (n.getClassBody() != null && simpleName(n.getIdentifier()).contains("Random")) hit(n.getIdentifier());
          return super.visitNewClass(n, v);
        }

        /** generate(x)：x 必须是本文件里声明成 SecureRandom 的字段（直接写名字或 this. / 类名. 前缀） */
        @Override
        public Void visitMethodInvocation(com.sun.source.tree.MethodInvocationTree mi, Void v) {
          Tree sel = mi.getMethodSelect();
          String name = sel instanceof MemberSelectTree ms ? ms.getIdentifier().toString() : sel instanceof IdentifierTree id ? id.getName().toString() : "";
          if (name.equals("generate") && mi.getArguments().size() == 1) {
            Tree arg = mi.getArguments().get(0);
            String argName = arg instanceof IdentifierTree id ? id.getName().toString() : arg instanceof MemberSelectTree ms ? ms.getIdentifier().toString() : null;
            if (argName == null || !secureFields.contains(argName)) hit(mi);
          }
          return super.visitMethodInvocation(mi, v);
        }

        @Override
        public Void visitMemberSelect(MemberSelectTree m, Void v) {
          String name = m.getIdentifier().toString();
          String owner = m.getExpression().toString();
          if (WEAK_TYPES.contains(name) || name.equals("setSeed")
              || name.equals("random") && (owner.equals("Math") || owner.endsWith(".Math"))
              || (name.equals("getDefault") || name.equals("of")) && (owner.equals("RandomGenerator") || owner.endsWith(".RandomGenerator"))) {
            hit(m);
            return null;
          }
          return super.visitMemberSelect(m, v);
        }
      }.scan(u, null);
    }
    return out;
  }

  static String simpleName(Tree t) {
    String s = t.toString();
    int lt = s.indexOf('<');
    if (lt >= 0) s = s.substring(0, lt);
    return s.substring(s.lastIndexOf('.') + 1);
  }

  /** main 代码里调 overrideForTest 的地方（声明本身是方法定义，不是调用；注释不算） */
  static List<String> overrideCalls(String src) throws IOException {
    JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
    JavaFileObject obj = new SimpleJavaFileObject(URI.create("string:///X.java"), JavaFileObject.Kind.SOURCE) {
      @Override
      public CharSequence getCharContent(boolean ignoreEncodingErrors) {
        return src;
      }
    };
    JavacTask task = (JavacTask) jc.getTask(null, null, d -> {}, List.of("-proc:none"), null, List.of(obj));
    List<String> out = new ArrayList<>();
    for (CompilationUnitTree u : task.parse()) {
      new TreeScanner<Void, Void>() {
        @Override
        public Void visitIdentifier(IdentifierTree id, Void v) {
          if (id.getName().contentEquals("overrideForTest")) out.add(id.toString());
          return null;
        }

        @Override
        public Void visitMemberSelect(MemberSelectTree m, Void v) {
          if (m.getIdentifier().contentEquals("overrideForTest")) out.add(m.toString());
          return super.visitMemberSelect(m, v);
        }

        @Override
        public Void visitMemberReference(com.sun.source.tree.MemberReferenceTree m, Void v) {
          if (m.getName().contentEquals("overrideForTest")) out.add(m.toString());
          return super.visitMemberReference(m, v);
        }
      }.scan(u, null);
    }
    return out;
  }

  /** 能当随机源、却不是 SecureRandom 的字段（声明类型、实际值的类、算法） */
  static List<String> nonSecureSources(Class<?> c) throws IllegalAccessException {
    List<String> out = new ArrayList<>();
    for (Field f : c.getDeclaredFields()) {
      if (!RandomGenerator.class.isAssignableFrom(f.getType()) && !Random.class.isAssignableFrom(f.getType())) continue;
      if (f.getType() != SecureRandom.class) out.add(f.getName() + " 声明成 " + f.getType().getName());
      if (Modifier.isStatic(f.getModifiers())) {
        f.setAccessible(true);
        Object v = f.get(null);
        if (v == null || v.getClass() != SecureRandom.class) out.add(f.getName() + " 的值是 " + (v == null ? "null" : v.getClass().getName()));
        else if ("SHA1PRNG".equalsIgnoreCase(((SecureRandom) v).getAlgorithm())) out.add(f.getName() + " 的算法是 SHA1PRNG");
      }
    }
    return out;
  }

  static long sourceCount(Class<?> c) {
    return Stream.of(c.getDeclaredFields()).filter(f -> RandomGenerator.class.isAssignableFrom(f.getType()) || Random.class.isAssignableFrom(f.getType())).count();
  }

  @Test
  @DisplayName("PR #31 🟡4 customer 包（main）不用 java.util.Random / ThreadLocalRandom / SplittableRandom / Math.random / RandomGenerator.getDefault")
  void 包里没有弱随机源() throws IOException {
    assertThat(CUSTOMER_MAIN).isDirectory();
    List<String> bad = new ArrayList<>();
    int files = 0;
    try (Stream<Path> s = Files.walk(CUSTOMER_MAIN)) {
      for (Path p : s.filter(x -> x.toString().endsWith(".java")).toList()) {
        files++;
        for (String w : weakRandom(Files.readString(p, StandardCharsets.UTF_8))) bad.add(CUSTOMER_MAIN.relativize(p) + ":" + w);
      }
    }
    assertThat(files).as("扫到了 customer 包的源文件").isGreaterThanOrEqualTo(3);
    assertThat(bad).isEmpty();
  }

  @Test
  @DisplayName("PR #31 🟡4 生成器的随机源字段声明类型和值都是 SecureRandom")
  void 生成器用SecureRandom() throws Exception {
    assertThat(sourceCount(CustomerNoGenerator.class)).as("生成器里有随机源字段").isPositive();
    assertThat(nonSecureSources(CustomerNoGenerator.class)).isEmpty();
  }

  @Test
  @DisplayName("PR #31 🟡4 反例：审查的写法（生成器换成 java.util.Random）和其他弱随机源写法都被认出来；注释、字符串、SecureRandom、RandomGenerator 参数类型不算")
  void 源码反例() throws IOException {
    // B1 起 generate 的参数不是 SecureRandom 字段也算一处，所以 generate(弱随机源) 是 2 处
    assertThat(weakRandom(field("private static final Random RANDOM = new Random();"))).hasSize(2);
    assertThat(weakRandom(stmt("return CustomerNo.generate(new java.util.Random());"))).hasSize(2);
    assertThat(weakRandom("import java.util.Random;\nclass X {}")).hasSize(1);
    assertThat(weakRandom(stmt("return CustomerNo.generate(ThreadLocalRandom.current());"))).hasSize(2);
    assertThat(weakRandom(stmt("return CustomerNo.generate(java.util.concurrent.ThreadLocalRandom.current());"))).hasSize(2);
    assertThat(weakRandom(stmt("var r = new SplittableRandom(1); return r;"))).hasSize(1);
    assertThat(weakRandom(stmt("return Math . random();"))).hasSize(1);
    assertThat(weakRandom(stmt("return java.lang.Math.random();"))).hasSize(1);
    assertThat(weakRandom(stmt("return CustomerNo.generate(RandomGenerator.getDefault());"))).hasSize(2);
    assertThat(weakRandom(stmt("return CustomerNo.generate(RandomGenerator.of(\"L64X128MixRandom\"));"))).hasSize(2);
    assertThat(weakRandom(stmt("return RandomGeneratorFactory.getDefault();"))).hasSize(1);
    // 正例
    assertThat(weakRandom(field("private static final SecureRandom RANDOM = new SecureRandom();"))).isEmpty();
    assertThat(weakRandom("class X { static String generate(RandomGenerator random) { return null; } }")).isEmpty();
    assertThat(weakRandom("import java.util.random.RandomGenerator;\nclass X {}")).isEmpty();
    assertThat(weakRandom(stmt("// 不许用 java.util.Random\n/* Math.random */ String s = \"new Random()\"; return s;"))).isEmpty();
  }

  static String field(String decl) {
    return "class X {\n" + decl + "\n}";
  }

  static String stmt(String body) {
    return "class X {\nObject m() {\n" + body + "\n}\n}";
  }

  static class WeakDeclared {
    static final Random RANDOM = new Random();
  }

  static class WeakValue {
    static final RandomGenerator RANDOM = new Random();
  }

  static class Secure {
    static final SecureRandom RANDOM = new SecureRandom();
  }

  @Test
  @DisplayName("PR #31 🟡4 反例：随机源字段声明成 Random、声明成 RandomGenerator 但值是 Random，都被认出来")
  void 字段反例() throws Exception {
    assertThat(nonSecureSources(WeakDeclared.class)).hasSize(2);
    assertThat(nonSecureSources(WeakValue.class)).hasSize(2);
    assertThat(nonSecureSources(Secure.class)).isEmpty();
    assertThat(sourceCount(Secure.class)).isEqualTo(1);
  }
  @Test
  @DisplayName("B1 核对 🟡6 反例：setSeed（字段、this.、裸调用）、自己实现（implements RandomGenerator、extends SecureRandom、extends SecureRandomSpi）、匿名实现、generate 传 lambda / 方法引用 / 局部变量，都被认出来")
  void 源码反例B1() throws IOException {
    // setSeed：审查点名 + 两种同类
    assertThat(weakRandom(field("private static final SecureRandom R = new SecureRandom();\nstatic { R.setSeed(42L); }"))).hasSize(1);
    assertThat(weakRandom(field("private final SecureRandom r = new SecureRandom();\nvoid m() { this.r.setSeed(new byte[] {1}); }"))).hasSize(1);
    assertThat(weakRandom("class X extends java.io.InputStream { void m() { setSeed(1L); } public int read() { return 0; } }")).hasSize(1);
    // 自己实现：审查点名（implements RandomGenerator）+ 两种同类
    assertThat(weakRandom("class W implements java.util.random.RandomGenerator { public long nextLong() { return 4; } }")).hasSize(1);
    assertThat(weakRandom("class W extends java.security.SecureRandom { public void nextBytes(byte[] b) {} }")).hasSize(1);
    assertThat(weakRandom("class W extends java.security.SecureRandomSpi { protected void engineSetSeed(byte[] s) {} protected void engineNextBytes(byte[] b) {}"
        + " protected byte[] engineGenerateSeed(int n) { return null; } }")).hasSize(1);
    // 匿名实现：审查点名 + 两种同类
    assertThat(weakRandom(field("static final RandomGenerator G = new RandomGenerator() { public long nextLong() { return 4; } };"))).hasSize(1);
    assertThat(weakRandom(field("static final SecureRandom G = new SecureRandom() { public void nextBytes(byte[] b) {} };"))).hasSize(1);
    assertThat(weakRandom(field("static final java.util.random.RandomGenerator G = new java.util.random.RandomGenerator() { public long nextLong() { return 4; } };")))
        .hasSize(1);
    // generate 的参数：lambda、方法引用、局部变量（RandomGenerator 只有 nextLong 一个抽象方法，lambda 就是一个实现）
    assertThat(weakRandom(stmt("return CustomerNo.generate(() -> 4L);"))).hasSize(1);
    assertThat(weakRandom(stmt("return CustomerNo.generate(System::nanoTime);"))).hasSize(1);
    assertThat(weakRandom(stmt("RandomGenerator g = () -> 4L; return CustomerNo.generate(g);"))).hasSize(1);
    // 正例：生成器现在的写法
    assertThat(weakRandom("class G { private static final SecureRandom RANDOM = new SecureRandom();\n static String n() { return CustomerNo.generate(RANDOM); } }"))
        .isEmpty();
    assertThat(weakRandom("class G { private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();\n"
        + " static String n() { return CustomerNo.generate(G.RANDOM); } }")).isEmpty();
  }

  static class Sha1 {
    static final SecureRandom RANDOM;

    static {
      try {
        RANDOM = SecureRandom.getInstance("SHA1PRNG");
      } catch (java.security.NoSuchAlgorithmException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  static class Sub {
    static final SecureRandom RANDOM = new SecureRandom() {
      @Override
      public void nextBytes(byte[] b) {}
    };
  }

  static class Drbg {
    static final SecureRandom RANDOM;

    static {
      try {
        RANDOM = SecureRandom.getInstance("DRBG");
      } catch (java.security.NoSuchAlgorithmException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  @Test
  @DisplayName("B1 核对 🟡6 反例：字段值是 SHA1PRNG、是 SecureRandom 的匿名子类，都被认出来；DRBG、默认（实测 NativePRNG）不算；生成器的算法不是 SHA1PRNG")
  void 算法反例() throws Exception {
    assertThat(nonSecureSources(Sha1.class)).containsExactly("RANDOM 的算法是 SHA1PRNG");
    assertThat(nonSecureSources(Sub.class)).singleElement().asString().startsWith("RANDOM 的值是 ");
    assertThat(nonSecureSources(Drbg.class)).isEmpty();
    assertThat(nonSecureSources(Secure.class)).isEmpty();
    Field f = CustomerNoGenerator.class.getDeclaredField("RANDOM");
    f.setAccessible(true);
    assertThat(((SecureRandom) f.get(null)).getAlgorithm()).isNotEqualToIgnoringCase("SHA1PRNG");
  }

  static final Path MAIN = Path.of("src/main/java");

  @Test
  @DisplayName("B1 核对 🟢 main 代码里没有调 overrideForTest 的（测试用的替换入口）；反例：直接调、带类名调、方法引用都认得出，注释和声明不算")
  void main不调overrideForTest() throws IOException {
    List<String> bad = new ArrayList<>();
    int files = 0;
    try (Stream<Path> s = Files.walk(MAIN)) {
      for (Path p : s.filter(x -> x.toString().endsWith(".java")).toList()) {
        files++;
        for (String c : overrideCalls(Files.readString(p, StandardCharsets.UTF_8))) bad.add(MAIN.relativize(p) + "：" + c);
      }
    }
    assertThat(files).isGreaterThan(50);
    assertThat(bad).isEmpty();
    assertThat(overrideCalls(stmt("return overrideForTest(() -> \"C\");"))).hasSize(1);
    assertThat(overrideCalls(stmt("return CustomerNoGenerator.overrideForTest(() -> \"C\");"))).hasSize(1);
    assertThat(overrideCalls(stmt("java.util.function.Function<Object, Object> f = CustomerNoGenerator::overrideForTest; return f;"))).hasSize(1);
    assertThat(overrideCalls("class X {\n/** {@link #overrideForTest} */\nstatic Object overrideForTest(Object o) { return o; }\n}")).isEmpty();
  }
}
