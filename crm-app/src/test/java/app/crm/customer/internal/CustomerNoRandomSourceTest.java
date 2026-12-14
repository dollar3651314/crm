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
 * 客户号的随机源只许是 SecureRandom（PR #31 审查 🟡4：把生成器换成 java.util.Random，原来所有测试仍是绿的）。两道：
 * <ol>
 *   <li>源码（Java 解析器读，注释和字符串不算）：customer 包（main）里不许出现 {@code Random}、{@code ThreadLocalRandom}、{@code SplittableRandom}
 *       这几个类名（不管有没有包名前缀）、{@code Math.random}、{@code RandomGenerator.getDefault / of}、{@code RandomGeneratorFactory}；</li>
 *   <li>反射：{@link CustomerNoGenerator} 里凡是能当随机源的字段（类型是 {@link RandomGenerator} 或 {@link Random} 的子类型）声明类型和实际值都必须是
 *       {@link SecureRandom}，而且至少有一个。</li>
 * </ol>
 * 拦不了（靠审查）：别的包里造好 Random 再传进 customer 包；反射 / 方法句柄拼出来的类名；SecureRandom 的子类自己写弱实现；
 * {@code SecureRandom.getInstance("某个弱算法")}（JDK 自带的都是强算法）。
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
      new TreeScanner<Void, Void>() {
        void hit(Tree t) {
          out.add(u.getLineMap().getLineNumber(pos.getStartPosition(u, t)) + "：" + t);
        }

        @Override
        public Void visitIdentifier(IdentifierTree id, Void v) {
          if (WEAK_TYPES.contains(id.getName().toString())) hit(id);
          return null;
        }

        @Override
        public Void visitMemberSelect(MemberSelectTree m, Void v) {
          String name = m.getIdentifier().toString();
          String owner = m.getExpression().toString();
          if (WEAK_TYPES.contains(name)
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

  /** 能当随机源、却不是 SecureRandom 的字段（声明类型或实际值） */
  static List<String> nonSecureSources(Class<?> c) throws IllegalAccessException {
    List<String> out = new ArrayList<>();
    for (Field f : c.getDeclaredFields()) {
      if (!RandomGenerator.class.isAssignableFrom(f.getType()) && !Random.class.isAssignableFrom(f.getType())) continue;
      if (f.getType() != SecureRandom.class) out.add(f.getName() + " 声明成 " + f.getType().getName());
      if (Modifier.isStatic(f.getModifiers())) {
        f.setAccessible(true);
        Object v = f.get(null);
        if (!(v instanceof SecureRandom)) out.add(f.getName() + " 的值是 " + (v == null ? "null" : v.getClass().getName()));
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
    assertThat(weakRandom(field("private static final Random RANDOM = new Random();"))).hasSize(2);
    assertThat(weakRandom(stmt("return CustomerNo.generate(new java.util.Random());"))).hasSize(1);
    assertThat(weakRandom("import java.util.Random;\nclass X {}")).hasSize(1);
    assertThat(weakRandom(stmt("return CustomerNo.generate(ThreadLocalRandom.current());"))).hasSize(1);
    assertThat(weakRandom(stmt("return CustomerNo.generate(java.util.concurrent.ThreadLocalRandom.current());"))).hasSize(1);
    assertThat(weakRandom(stmt("var r = new SplittableRandom(1); return r;"))).hasSize(1);
    assertThat(weakRandom(stmt("return Math . random();"))).hasSize(1);
    assertThat(weakRandom(stmt("return java.lang.Math.random();"))).hasSize(1);
    assertThat(weakRandom(stmt("return CustomerNo.generate(RandomGenerator.getDefault());"))).hasSize(1);
    assertThat(weakRandom(stmt("return CustomerNo.generate(RandomGenerator.of(\"L64X128MixRandom\"));"))).hasSize(1);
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
}
