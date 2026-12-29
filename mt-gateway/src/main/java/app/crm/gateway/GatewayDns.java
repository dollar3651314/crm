package app.crm.gateway;

import java.security.Security;

/**
 * 网关 JVM 的 DNS 缓存（crm-gateway-reconnect#1）。JDK 默认把"查不到"缓存 10 秒（{@code networkaddress.cache.negative.ttl}）、
 * 查到的缓存 30 秒（{@code networkaddress.cache.ttl}）。
 *
 * <p>为什么要改（本机 docker 实测证实）：mt5-sim 容器停着时 Docker 内置 DNS 查不到 {@code mt5-sim}；网关这时恰好要新建连接
 * （正缓存已过期）→ 查不到被缓存 10 秒，模拟器起来以后这 10 秒里每次调用都报"地址解析不了"（JDK HttpClient 包成 ConnectException），
 * 网关判成 REFUSED。#230 e2e-demo：32.9 秒查不到 → 37.1 秒"立即同步"的 group/get REFUSED → 47.9 秒才恢复，正好 10 秒窗口。
 * 换版本时 crm update 删掉旧容器、起新容器，IP 可能变，30 秒的正缓存也会让网关连旧地址。
 *
 * <p>改成：查不到缓存 {@link #NEGATIVE_TTL} 秒（不缓存的话外部 DNS 出问题时每次调用都查一遍；1 秒内的重复调用共用一次结果），
 * 查到的缓存 {@link #TTL} 秒。只在新建连接时才查（连接池复用的连接不查），对 DNS 的压力受限速（每秒 ≤ 20 次调用）约束。
 * 必须在 JVM 第一次解析域名之前设（{@code InetAddressCachePolicy} 只读一次），所以在 {@link GatewayApplication#main} 第一行调。
 * 启动参数里写了老式的 {@code -Dsun.net.inetaddr.ttl} / {@code -Dsun.net.inetaddr.negative.ttl} 时以启动参数为准。
 */
public final class GatewayDns {
  public static final String TTL = "5";
  public static final String NEGATIVE_TTL = "1";

  private GatewayDns() {}

  public static void apply() {
    if (System.getProperty("sun.net.inetaddr.ttl") == null) Security.setProperty("networkaddress.cache.ttl", TTL);
    if (System.getProperty("sun.net.inetaddr.negative.ttl") == null) Security.setProperty("networkaddress.cache.negative.ttl", NEGATIVE_TTL);
  }
}
