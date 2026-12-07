package app.crm.mt5sim;

import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** application.yml 里 mt5-sim 下的配置。 */
@ConfigurationProperties("mt5-sim")
public record SimProperties(
    long firstLogin,
    String timeRule,
    List<String> groups,
    Map<String, Double> contractSizes,
    int webhookTimeoutMs) {}
