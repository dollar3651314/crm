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
  @Bean
  WebServerFactoryCustomizer<TomcatServletWebServerFactory> slowKycUpload(@Value("${crm.kyc.upload.max-seconds}") long maxSeconds,
      @Value("${crm.kyc.upload.grace-seconds}") long graceSeconds, @Value("${crm.kyc.upload.min-bytes-per-second}") long minBytesPerSecond) {
    return f -> f.addEngineValves(new SlowUploadValve(maxSeconds, graceSeconds, minBytesPerSecond));
  }
}
