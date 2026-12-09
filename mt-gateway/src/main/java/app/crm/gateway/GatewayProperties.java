package app.crm.gateway;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * application.yml 里 mt-gateway 下的配置。MT5 Manager 的登录名和密码只从环境变量进来（Amos 在服务器上填，底线 1），仓库里没有值。
 * commands：允许转给 MT5 的命令（白名单，技术方案 1.3："只放行清单里列出的命令，不做通用转发"）。
 */
@ConfigurationProperties("mt-gateway")
public record GatewayProperties(String mt5Url, String managerLogin, String managerPassword, Duration timeout, List<String> commands) {}
