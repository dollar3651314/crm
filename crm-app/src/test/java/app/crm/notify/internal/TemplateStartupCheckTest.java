package app.crm.notify.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/** 启动检查 TemplateStartupCheck（PR #19 运维安全审查 🟢2、测试审查 🟡3 的库里检查）：Flyway 跑完的库过得了；缺行、写法不对的拒绝启动。 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-template-startup")
@ActiveProfiles("test")
class TemplateStartupCheckTest {
  @Autowired
  TemplateRepo repo;

  @Test
  @DisplayName("Flyway 跑完的库：10 个键 × 中英的当前版本都在，都过 TemplateText.check")
  void 库里的模板都过检查() {
    List<TemplateRepo.Row> cur = repo.allCurrent();
    assertThat(cur).hasSize(20);
    assertThat(TemplateStartupCheck.problems(cur)).isEmpty();
  }

  static List<TemplateRepo.Row> replace(List<TemplateRepo.Row> rows, String key, String lang, String subject, String body) {
    List<TemplateRepo.Row> out = new ArrayList<>();
    for (TemplateRepo.Row r : rows) {
      if (r.key().equals(key) && r.lang().equals(lang)) {
        if (subject != null) out.add(new TemplateRepo.Row(r.key(), r.lang(), r.version(), subject, body, r.byType(), r.byId(), r.byName(), r.at()));
      } else out.add(r);
    }
    return out;
  }

  @Test
  @DisplayName("反例：缺英文行、正文带网址、少必须的变量都报；有问题时启动直接失败，信息里有键和字段")
  void 反例() {
    List<TemplateRepo.Row> cur = repo.allCurrent();
    assertThat(TemplateStartupCheck.problems(replace(cur, "STAFF_CODE", "en", null, null))).containsExactly("STAFF_CODE 当前版本缺英文");
    assertThat(TemplateStartupCheck.problems(replace(cur, "STAFF_INVITE", "zh", "邀请", "访问 evil.com 登录 {link} {role} {deadline}")))
        .containsExactly("STAFF_INVITE/zh.body：LINK evil.com");
    assertThat(TemplateStartupCheck.problems(replace(cur, "E49_ALERT", "zh", "提醒", "{operator} {staffId}"))).containsExactly("E49_ALERT/zh.body：MISSING_VAR reason");
    TemplateRepo bad = new TemplateRepo(null) {
      @Override
      public List<Row> allCurrent() {
        return replace(cur, "STAFF_CODE", "en", null, null);
      }
    };
    assertThatThrownBy(() -> new TemplateStartupCheck(bad).afterSingletonsInstantiated()).isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("拒绝启动").hasMessageContaining("STAFF_CODE 当前版本缺英文");
    new TemplateStartupCheck(repo).afterSingletonsInstantiated();
  }
}
