package app.crm.mt5sim;

import org.springframework.stereotype.Component;

/**
 * Manager 会话（技术方案 4.1、12.4，测试审查 🔴4）。模拟器启动时会话是有效的（不要求先登录，方便单独测接口——和真实 MT5 的差异）；
 * 注入 {@code unauthorized} 或 {@code session_expired} 异常后会话作废：之后除了握手以外的所有 /api/ 调用都回这个 retcode，
 * 直到重新做一遍 {@code auth/start} → {@code auth/answer}。{@link #handshakes()} 记成功握手的次数，联调测试用它断言"确实重新握手了"。
 */
@Component
public class Session {
  private boolean valid = true;
  private String retcode;
  private boolean started;
  private int handshakes;

  public synchronized void invalidate(String retcode) {
    valid = false;
    this.retcode = retcode;
    started = false;
  }

  /** 作废时返回要回的 retcode，有效时返回 null。 */
  public synchronized String rejectRetcode() {
    return valid ? null : retcode;
  }

  public synchronized void start() {
    started = true;
  }

  /** auth/answer：前面有 auth/start 才算握手成功。 */
  public synchronized boolean answer() {
    if (!started) return false;
    started = false;
    valid = true;
    retcode = null;
    handshakes++;
    return true;
  }

  public synchronized boolean valid() {
    return valid;
  }

  public synchronized int handshakes() {
    return handshakes;
  }

  public synchronized void reset() {
    valid = true;
    retcode = null;
    started = false;
    handshakes = 0;
  }
}
