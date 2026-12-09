package app.crm.common.web;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.apache.catalina.valves.RemoteIpValve;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.tomcat.ConfigurableTomcatWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.stereotype.Component;

/**
 * 客户端 IP 的来源（技术方案 8.1；PR #8 运维安全 🔴1）。Tomcat 只采信 {@code crm.net.trusted-proxies}（{@code CRM_TRUSTED_PROXIES}，逗号分隔的确切地址，
 * 测试环境是 web 容器的固定地址）传来的 {@code X-Forwarded-For}；别的来源（crm-net 里别的容器直连、本机）带这个头一律不认，包括想冒充 127.0.0.1。
 * 为空 = 谁的都不认。不用 Spring 默认的"内网网段都可信"（{@code server.forward-headers-strategy=native} 的默认值）。
 * <p>
 * {@code crm.net.unreliable-client-ips}（{@code CRM_UNRELIABLE_CLIENT_IPS}）：看到这些地址说明真实客户端 IP 丢了（例如经 Docker 端口映射进来、
 * 在 crm-app 看来都是网桥网关地址），白名单和按 IP 限次都不可靠，由 {@link #unreliable} 交给调用方处理（后台登录：生产拒绝、测试环境告警放行）。
 */
@Component
public class TrustedProxies implements WebServerFactoryCustomizer<ConfigurableTomcatWebServerFactory> {
  private static final Logger log = LoggerFactory.getLogger(TrustedProxies.class);
  private static final Pattern LITERAL = Pattern.compile("[0-9A-Fa-f:.]+");

  private final List<String> trusted;
  private final Set<String> unreliable;

  public TrustedProxies(@Value("${crm.net.trusted-proxies:}") String trusted, @Value("${crm.net.unreliable-client-ips:}") String unreliable) {
    this.trusted = addresses(trusted, "crm.net.trusted-proxies");
    this.unreliable = addresses(unreliable, "crm.net.unreliable-client-ips").stream().collect(Collectors.toUnmodifiableSet());
  }

  /** 逗号分隔的确切 IP（不收网段、不收主机名）；写错就拒绝启动 */
  static List<String> addresses(String text, String name) {
    List<String> out = new ArrayList<>();
    if (text == null) return out;
    for (String part : text.split("[,，\\s]+")) {
      if (part.isBlank()) continue;
      String v = part.strip();
      if (!LITERAL.matcher(v).matches()) throw new IllegalStateException(name + " 里的 " + v + " 不是 IP 地址");
      try {
        out.add(InetAddress.getByName(v).getHostAddress());
      } catch (java.net.UnknownHostException e) {
        throw new IllegalStateException(name + " 里的 " + v + " 不是 IP 地址", e);
      }
    }
    return out;
  }

  /** RemoteIpValve 的 internalProxies：只匹配这几个确切地址；没有就返回空串（Tomcat 视为没有可信代理） */
  static String regex(List<String> ips) {
    return ips.stream().map(Pattern::quote).collect(Collectors.joining("|"));
  }

  @Override
  public void customize(ConfigurableTomcatWebServerFactory factory) {
    RemoteIpValve v = new RemoteIpValve();
    v.setRemoteIpHeader("X-Forwarded-For");
    v.setProtocolHeader("X-Forwarded-Proto");
    v.setInternalProxies(regex(trusted));
    v.setTrustedProxies("");
    factory.addEngineValves(v);
    log.info("只采信这些地址传来的 X-Forwarded-For：{}", trusted.isEmpty() ? "（没有）" : trusted);
  }

  /** 这个客户端 IP 是不是"真实 IP 已经丢了"的那几个地址 */
  public boolean unreliable(String ip) {
    if (ip == null || unreliable.isEmpty()) return false;
    try {
      return unreliable.contains(InetAddress.getByName(ip).getHostAddress());
    } catch (java.net.UnknownHostException e) {
      return false;
    }
  }
}
