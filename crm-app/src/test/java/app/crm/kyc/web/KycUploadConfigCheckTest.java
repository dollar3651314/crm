package app.crm.kyc.web;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** crm-a-batch#1#9（#304 审查 🟢3）：证件上传慢速保护的三个数启动时核对范围，0、负数、宽限期 ≥ 总时长都拒绝启动 */
class KycUploadConfigCheckTest {
  @Test
  @DisplayName("默认值和边界值通过；0、负数、超范围、宽限期不小于总时长都抛错并写明是哪个变量")
  void ranges() {
    assertThatCode(() -> KycUploadConfig.check(120, 10, 10240)).doesNotThrowAnyException();
    assertThatCode(() -> KycUploadConfig.check(2, 1, 1)).doesNotThrowAnyException();
    assertThatCode(() -> KycUploadConfig.check(3600, 3599, 100L * 1024 * 1024)).doesNotThrowAnyException();
    assertThatThrownBy(() -> KycUploadConfig.check(0, 10, 10240)).isInstanceOf(IllegalStateException.class).hasMessageContaining("CRM_KYC_UPLOAD_MAX_SECONDS");
    assertThatThrownBy(() -> KycUploadConfig.check(1, 1, 10240)).hasMessageContaining("CRM_KYC_UPLOAD_MAX_SECONDS");
    assertThatThrownBy(() -> KycUploadConfig.check(6, 6, 10240)).hasMessageContaining("CRM_KYC_UPLOAD_GRACE_SECONDS");
    assertThatThrownBy(() -> KycUploadConfig.check(3601, 10, 10240)).hasMessageContaining("CRM_KYC_UPLOAD_MAX_SECONDS");
    assertThatThrownBy(() -> KycUploadConfig.check(120, 0, 10240)).hasMessageContaining("CRM_KYC_UPLOAD_GRACE_SECONDS");
    assertThatThrownBy(() -> KycUploadConfig.check(120, 120, 10240)).hasMessageContaining("CRM_KYC_UPLOAD_GRACE_SECONDS");
    assertThatThrownBy(() -> KycUploadConfig.check(120, 10, 0)).hasMessageContaining("CRM_KYC_UPLOAD_MIN_BYTES_PER_SECOND");
    assertThatThrownBy(() -> KycUploadConfig.check(120, 10, -1)).hasMessageContaining("CRM_KYC_UPLOAD_MIN_BYTES_PER_SECOND");
    assertThatThrownBy(() -> KycUploadConfig.check(120, 10, 100L * 1024 * 1024 + 1)).hasMessageContaining("CRM_KYC_UPLOAD_MIN_BYTES_PER_SECOND");
  }

  @Test
  @DisplayName("装 Tomcat 阀门的那个 Bean 在建之前就核对（写成 0 起不来）")
  void beanChecks() {
    assertThatThrownBy(() -> new KycUploadConfig().slowKycUpload(120, 10, 0)).isInstanceOf(IllegalStateException.class);
  }
}
