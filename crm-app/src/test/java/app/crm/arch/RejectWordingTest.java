package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 资金和佣金的"驳回"只说"已驳回"（crm-regression-fix-a#1 🟡14 是"失败 / 已驳回"混用，#265 审查 🟡5 又出"未通过"——同类第 2 次，改成机器检查）：
 * funds、rebate 两个包的生产类里，字符串常量不许出现"未通过"（站内信、提醒、模板名、错误提示）。
 * KYC 认证"未通过"、IB 邀请"未通过"是别的业务口径，不在这两个包里，不管。
 * 拦不了（靠审查）：把"未"和"通过"分开拼；文字写在迁移的模板种子里（V28 / V40 的两个已登记进上线清单 G1 后台手改，以后新种子由审查看）。
 */
class RejectWordingTest {
  static final String WORD = "未通过";
  static final List<String> PACKAGES = List.of("app/crm/funds", "app/crm/rebate");

  /** 目录下全部类里含"未通过"的字符串常量："类名：常量" */
  static List<String> problems(Path root) throws IOException {
    List<String> bad = new ArrayList<>();
    if (!Files.isDirectory(root)) return bad;
    try (Stream<Path> s = Files.walk(root)) {
      for (Path p : s.filter(x -> x.toString().endsWith(".class")).sorted().toList()) {
        String name = root.relativize(p).toString().replace('\\', '/').replace(".class", "");
        for (String c : OutboxSqlTest.pool(Files.readAllBytes(p)).strings()) {
          if (c.contains(WORD)) bad.add(name + "：" + c);
        }
      }
    }
    return bad;
  }

  @Test
  @DisplayName("funds、rebate 的生产代码不写\"未通过\"，驳回一律说\"已驳回\"")
  void productionSaysRejected() throws IOException {
    List<String> bad = new ArrayList<>();
    for (String pkg : PACKAGES) {
      Path dir = AuditTableRefsTest.CLASSES.resolve(pkg);
      assertThat(dir).as("包目录要在（改名要同步改这里）").isDirectory();
      bad.addAll(problems(dir));
    }
    assertThat(bad).isEmpty();
  }

  @Test
  @DisplayName("反例：本类里故意写的\"出金未通过\"能扫出来（证明扫描生效）")
  void scannerSeesWord() throws IOException {
    String sample = "RejectWordingTest：出金未通过";
    assertThat(sample).isNotEmpty();
    assertThat(problems(AuditTableRefsTest.TEST_CLASSES.resolve("app/crm/arch")))
        .anyMatch(x -> x.startsWith("RejectWordingTest：") && x.contains("出金未通过"));
  }
}
