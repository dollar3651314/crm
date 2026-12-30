package app.crm.kyc.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.arch.TestRows;
import app.crm.common.error.BizException;
import app.crm.kyc.KycSamples;
import app.crm.kyc.api.Kyc;
import app.crm.portal.PortalTestSupport;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;

/** crm-regression-fix-a#1 X22：已认证客户再提交认证回真实原因 409 KYC_ALREADY_VERIFIED */
@ExtendWith(TestRows.CleanupAfterClass.class)
class KycAlreadyVerifiedTest extends PortalTestSupport {
  @Autowired
  KycService service;

  Path dir() {
    return Path.of(service.orphans().dir());
  }

  long apps(long customerId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM kyc_application WHERE customer_id = ?", Long.class, customerId);
  }

  long agreements(long customerId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM customer_agreement WHERE customer_id = ?", Long.class, customerId);
  }

  long filesOnDisk() throws Exception {
    if (!Files.isDirectory(dir())) return 0;
    try (var s = Files.list(dir())) {
      return s.count();
    }
  }

  void refused(long customerId, ThrowingCallable call, String code) throws Exception {
    long a = apps(customerId);
    long g = agreements(customerId);
    long f = filesOnDisk();
    assertThatThrownBy(call).isInstanceOf(BizException.class).extracting(e -> ((BizException) e).code()).as(code).isEqualTo(code);
    assertThat(apps(customerId)).as(code + "：没留单").isEqualTo(a);
    assertThat(agreements(customerId)).as(code + "：没写协议").isEqualTo(g);
    assertThat(filesOnDisk()).as(code + "：没留文件").isEqualTo(f);
  }

  static Kyc.Submit idCard() {
    return KycSamples.of("ID_CARD", "E" + Long.toString(System.nanoTime(), 36).toUpperCase(), "2030-12-31", "1990-01-01", "TH", "TH",
        KycSamples.files("ID_FRONT", "ID_BACK"));
  }

  @Test
  @DisplayName("X22 已认证客户再提交认证：409 KYC_ALREADY_VERIFIED（以前报\"请选择居住国家\"，和真实原因对不上）——资料填全、只传文件都一样；不留单、不留文件、不写协议、审计不变；撤销认证后可以重新提交")
  void 已认证再提交() throws Exception {
    long a = seedVerifiedCustomer(uniqueEmail("x22"), PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    long app = service.submit(a, idCard(), PORTAL_IP);
    KycTestHooks.approve(service, app, staff("审核员"));
    long audits = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Long.class);
    refused(a, () -> service.submit(a, idCard(), PORTAL_IP), "KYC_ALREADY_VERIFIED");
    refused(a, () -> service.submit(a, KycSamples.resubmitFiles(KycSamples.files("SELFIE")), PORTAL_IP), "KYC_ALREADY_VERIFIED");
    assertThatThrownBy(() -> service.submit(a, KycSamples.resubmitFiles(KycSamples.files("SELFIE")), PORTAL_IP))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.getMessage()).isEqualTo("你已经通过认证，不用再提交");
        });
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Long.class)).as("被拒：审计不变").isEqualTo(audits);
    service.revoke(a, "测试撤销", staff("审核员"), "审核员", PORTAL_IP);
    long again = service.submit(a, idCard(), PORTAL_IP);
    assertThat(jdbc.queryForObject("SELECT status FROM kyc_application WHERE id = ?", String.class, again)).as("撤销后能重新提交").isEqualTo("SUBMITTED");
  }
}
