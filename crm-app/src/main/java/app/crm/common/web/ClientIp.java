package app.crm.common.web;

import jakarta.servlet.http.HttpServletRequest;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * 取客户端 IP（技术方案 8.1"客户端 IP 怎么取"）：<b>业务代码只调这一个函数</b>。只认 {@code getRemoteAddr()}：
 * Nginx 用 {@code X-Forwarded-For $remote_addr} 覆盖（不是追加），Tomcat 只采信 web 容器那一个地址传来的这个头（{@link TrustedProxies}），
 * 客户端自己带的、crm-net 里别的容器带的 {@code X-Forwarded-For} 都不起作用。
 */
public final class ClientIp {
  private static final Pattern LITERAL = Pattern.compile("[0-9A-Fa-f:.]+");

  private ClientIp() {}

  public static String of(HttpServletRequest req) {
    return req.getRemoteAddr();
  }

  /**
   * 限流计数用的键（技术方案 11.7）：IPv4 按整个地址；IPv6 按前 64 位（同一个 /64 里换地址绕不开），写成 {@code 2001:db8:1:2::/64}；
   * IPv4 映射的 IPv6 地址按 IPv4。认不出的原样返回。
   */
  public static String rateKey(String ip) {
    if (ip == null || !LITERAL.matcher(ip).matches()) return String.valueOf(ip);
    try {
      InetAddress a = InetAddress.getByName(ip);
      if (!(a instanceof Inet6Address)) return a.getHostAddress();
      byte[] b = a.getAddress();
      String h = HexFormat.of().formatHex(b, 0, 8);
      StringBuilder sb = new StringBuilder();
      for (int i = 0; i < 16; i += 4) {
        if (i > 0) sb.append(':');
        sb.append(Integer.toHexString(Integer.parseInt(h.substring(i, i + 4), 16)));
      }
      return sb.append("::/64").toString();
    } catch (java.net.UnknownHostException e) {
      return ip;
    }
  }

  /**
   * 汇总一层的限流键（PR #8 运维安全复审 🟡4）：IPv4 按 /24（{@code 203.0.113.0/24}），IPv6 按 /48（{@code 2001:db8:1::/48}）。
   * 登录先按这一层计数，超了直接拒、不再给每个 /64 建键，这样一个人手里的地址再多，每分钟在 Redis 里建的键也有上限，难以把 Redis 写满。
   */
  public static String wideKey(String ip) {
    if (ip == null || !LITERAL.matcher(ip).matches()) return String.valueOf(ip);
    try {
      InetAddress a = InetAddress.getByName(ip);
      byte[] b = a.getAddress();
      if (!(a instanceof Inet6Address)) return (b[0] & 0xff) + "." + (b[1] & 0xff) + "." + (b[2] & 0xff) + ".0/24";
      return Integer.toHexString(((b[0] & 0xff) << 8) | (b[1] & 0xff)) + ":" + Integer.toHexString(((b[2] & 0xff) << 8) | (b[3] & 0xff)) + ":"
          + Integer.toHexString(((b[4] & 0xff) << 8) | (b[5] & 0xff)) + "::/48";
    } catch (java.net.UnknownHostException e) {
      return ip;
    }
  }
}
