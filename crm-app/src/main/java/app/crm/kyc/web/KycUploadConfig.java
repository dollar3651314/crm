package app.crm.kyc.web;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 把证件上传的慢速保护（{@link SlowUploadValve}）装到内嵌 Tomcat 上；数在 application.yml 的 {@code crm.kyc.upload}。
 * 装在 Engine 这一层（最外面），不装在 Context：Tomcat 的错误页（Host 层）要在它的 finally 之前处理完。装在里面时，"不读剩下的请求体"一设，
 * Tomcat 就当这个请求出错、给 401 / 409 再去渲染一次错误页，错误页又经过 Spring 的 multipart 解析，反而把请求体读了（实测卡住，PR #29 第 2 轮）。
 */
@Configuration
class KycUploadConfig {
  /** 三个数的取值范围（crm-a-batch#1#9，#304 审查 🟢3）：写成 0、负数或离谱的值拒绝启动，不悄悄关掉保护或断掉所有上传 */
  static final long MAX_SECONDS_MIN = 2, MAX_SECONDS_MAX = 3600, MIN_BPS_MAX = 100L * 1024 * 1024;

  /**
   * 启动时核对：总时长 2～3600 秒（PortalHttpTest 用 6 秒测"太慢被断"）；宽限期 ≥ 1 秒且小于总时长；最低平均速度 1 字节 / 秒～100 MB / 秒。不对抛 {@link IllegalStateException}（crm-app 起不来，
   * 日志写明是哪个环境变量），比"0 = 每个上传一开始就被断"或"总时长 0 秒"上线后才发现好。
   */
  static void check(long maxSeconds, long graceSeconds, long minBytesPerSecond) {
    if (maxSeconds < MAX_SECONDS_MIN || maxSeconds > MAX_SECONDS_MAX) {
      throw new IllegalStateException("CRM_KYC_UPLOAD_MAX_SECONDS 要在 " + MAX_SECONDS_MIN + "～" + MAX_SECONDS_MAX + " 秒（现在 " + maxSeconds + "）");
    }
    if (graceSeconds < 1 || graceSeconds >= maxSeconds) {
      throw new IllegalStateException("CRM_KYC_UPLOAD_GRACE_SECONDS 要 ≥ 1 秒且小于 CRM_KYC_UPLOAD_MAX_SECONDS（现在 " + graceSeconds + " / " + maxSeconds + "）");
    }
    if (minBytesPerSecond < 1 || minBytesPerSecond > MIN_BPS_MAX) {
      throw new IllegalStateException("CRM_KYC_UPLOAD_MIN_BYTES_PER_SECOND 要在 1～" + MIN_BPS_MAX + " 字节 / 秒（现在 " + minBytesPerSecond + "）");
    }
  }

  @Bean
  WebServerFactoryCustomizer<TomcatServletWebServerFactory> slowKycUpload(@Value("${crm.kyc.upload.max-seconds}") long maxSeconds,
      @Value("${crm.kyc.upload.grace-seconds}") long graceSeconds, @Value("${crm.kyc.upload.min-bytes-per-second}") long minBytesPerSecond) {
    check(maxSeconds, graceSeconds, minBytesPerSecond);
    return f -> f.addEngineValves(new SlowUploadValve(maxSeconds, graceSeconds, minBytesPerSecond));
  }
}
