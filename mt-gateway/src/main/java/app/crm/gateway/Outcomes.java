package app.crm.gateway;

import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Set;

/**
 * 命令分类和结果判定（技术方案 4.1、4.2、4.3）：网关只做翻译，不猜业务。
 *
 * <p>结果只有四种：
 * <ul>
 *   <li>{@link Outcome#DONE}：retcode 是 0（例如 {@code 0 Done}）；</li>
 *   <li>{@link Outcome#REFUSED}：<b>确定没执行</b>——只认白名单里的码（参数错 3、账号不存在 13、保证金不够 10019），
 *       以及"连接还没建立就失败"；</li>
 *   <li>{@link Outcome#FAILED}：查询类命令明确失败（非 0 码），下一轮再查即可；</li>
 *   <li>{@link Outcome#UNKNOWN}：白名单以外的非 0 码、超时、连不上、HTTP 非 200、回包不是 JSON——<b>不知道做没做</b>，
 *       资金类一律按"不明"处理，不重发。</li>
 * </ul>
 */
public final class Outcomes {
  public enum Outcome { DONE, REFUSED, FAILED, UNKNOWN }

  /** 资金类：不重试；非 0 码只有这三个算"确定没执行"（先放这三个，实测后增删） */
  public static final Set<String> REFUSAL_CODES = Set.of("3", "13", "10019");

  /** 资金类命令（trade/balance、user/add、user/update）；查询类其它；批量拉单独给 60 秒 */
  public static final Set<String> FUND = Set.of("trade/balance", "user/add", "user/update");

  /**
   * 会改 MT5 数据的命令（crm-gateway-fund-replay#1）：资金类 + 改密码。连接层出错时网关不重试它们（见 {@link Mt5Client#execute}），
   * 每个请求对 MT5 最多发一次。改密码不算资金类（判定照查询类：失败就是失败），只是不重发。
   */
  public static final Set<String> WRITE = Set.of("trade/balance", "user/add", "user/update", "user/change_password");

  /** 批量拉：读超时 60 秒，一次上万条 */
  public static final Set<String> BATCH = Set.of("deal/get_batch", "user/get_batch", "user/account/get_batch",
      "group/next", "symbol/next", "group/total", "symbol/total", "user/logins", "deal/get_page");

  private Outcomes() {}

  public static RateLimiter.Kind kind(String command) {
    return FUND.contains(command) ? RateLimiter.Kind.FUND : RateLimiter.Kind.SYNC;
  }

  public static Duration readTimeout(String command, GatewayLimits limits) {
    if (FUND.contains(command)) return limits.fundReadTimeout();
    if (BATCH.contains(command)) return limits.batchReadTimeout();
    return limits.queryReadTimeout();
  }

  /** retcode 的数字部分；{@code null}/空/不是数字一律当不认识（→ 不明） */
  static Integer code(String retcode) {
    if (retcode == null) return null;
    String t = retcode.strip();
    int i = 0;
    while (i < t.length() && Character.isDigit(t.charAt(i))) i++;
    if (i == 0) return null;
    try {
      return Integer.valueOf(t.substring(0, i));
    } catch (NumberFormatException e) {
      return null;
    }
  }

  /** 会话失效：8 Not authorized / 8 Session expired（模拟器的 T1；真实 MT5 的原文实测后补） */
  public static boolean sessionLost(String retcode) {
    if (retcode == null) return false;
    String t = retcode.strip().toLowerCase();
    return t.startsWith("8 ") && (t.contains("author") || t.contains("session") || t.contains("login"));
  }

  /**
   * 一个 retcode 对一个命令意味着什么。{@code httpFailed} 表示 HTTP 层已经失败（超时、断连、非 200、不是 JSON），
   * 此时根本没有 retcode。
   */
  public static Outcome judge(String command, String retcode, boolean httpFailed, boolean connectFailed) {
    boolean fund = FUND.contains(command);
    if (httpFailed) {
      // "连接还没建立就失败"= 确定没发出；其它（读超时、连接被重置）都可能已经执行
      if (connectFailed) return Outcome.REFUSED;
      return fund ? Outcome.UNKNOWN : Outcome.FAILED;
    }
    Integer c = code(retcode);
    if (c != null && c == 0) return Outcome.DONE;
    if (c != null && fund && REFUSAL_CODES.contains(String.valueOf(c))) return Outcome.REFUSED;
    return fund ? Outcome.UNKNOWN : Outcome.FAILED;
  }

  /**
   * 连接层出错（crm-gateway-reconnect#1）：连接没建立（{@link #connectFailed}），或已建立的连接被重置 / 读到 EOF
   * （HTTP 层的 IOException，且不是读超时）。HTTP 非 200、回包不是 JSON、读超时都不算——那是 MT5 回了话或只是慢。
   * 只有 {@link Mt5Client} 自己包的传输异常（带 clientGen）才可能算。
   */
  static boolean connectionBroken(Mt5Client.Mt5Unknown e) {
    if (e.clientGen < 0) return false;
    if (connectFailed(e)) return true;
    for (Throwable t = e.getCause(); t != null; t = t.getCause()) {
      if (t instanceof HttpTimeoutException) return false;
    }
    return e.getCause() instanceof IOException;
  }

  /** HTTP 异常分类：连接还没建立（ConnectException / 连接超时）算没发出 */
  static boolean connectFailed(IOException e) {
    Throwable t = e;
    for (int i = 0; i < 6 && t != null; i++) {
      if (t instanceof java.net.ConnectException) return true;
      if (t instanceof java.net.http.HttpConnectTimeoutException) return true;
      if (t instanceof HttpTimeoutException) return false;
      t = t.getCause();
    }
    return false;
  }
}
