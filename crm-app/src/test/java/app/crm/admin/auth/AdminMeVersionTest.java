package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 后台顶栏的当前版本（crm-regression-fix-b）：镜像里的 CRM_REVISION 取前 8 位；不像提交号的一律当没有 */
class AdminMeVersionTest {
  @Test
  @DisplayName("完整提交号取前 8 位；7 位短号原样；空、null、大写、带空格以外的杂字一律 null")
  void shortRevision() {
    assertThat(AdminMeController.shortRevision("441a30c9d4e5f60718293a4b5c6d7e8f90a1b2c3")).isEqualTo("441a30c9");
    assertThat(AdminMeController.shortRevision("  441a30c9d4e5f607\n")).isEqualTo("441a30c9");
    assertThat(AdminMeController.shortRevision("441a30c")).isEqualTo("441a30c");
    assertThat(AdminMeController.shortRevision("")).isNull();
    assertThat(AdminMeController.shortRevision(null)).isNull();
    assertThat(AdminMeController.shortRevision("441A30C9")).isNull();
    assertThat(AdminMeController.shortRevision("local-dev")).isNull();
    assertThat(AdminMeController.shortRevision("441a30c9<script>")).isNull();
  }
}
