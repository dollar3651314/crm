package app.crm.mt5sim;

import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * application.yml 里 mt5-sim 下的配置。
 * controlEnabled：/sim/ 控制接口开不开（默认关，只在 dev、test profile 开）；callbackHosts：事件推送允许的回调主机（防 SSRF，默认只许本机）。
 */
@ConfigurationProperties("mt5-sim")
public record SimProperties(
    long firstLogin,
    String timeRule,
    List<String> groups,
    Map<String, Double> contractSizes,
    int webhookTimeoutMs,
    boolean controlEnabled,
    List<String> callbackHosts) {}
