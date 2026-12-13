package app.crm.kyc.web;

import java.net.SocketTimeoutException;

/**
 * 证件上传的"传得够不够快"（PR #29 第 2 轮 🟡2）：一次上传从收完请求头起算，
 * <ul>
 *   <li>总时长超过 {@code maxNanos} 就断（默认 120 秒）；</li>
 *   <li>过了 {@code graceNanos}（默认 10 秒）以后，平均速度低于 {@code minBytesPerSecond}（默认 10 KB/s）就断。</li>
 * </ul>
 * 只是算账，不碰网络：{@link SlowUploadValve} 每次从连接上读到东西（或读到头）后调 {@link #check}，超了抛 {@link TooSlow}。
 * 抛的是 {@link SocketTimeoutException} 的子类：Tomcat 读请求体时见到这一类会回 408 并关掉连接（{@code InputBuffer.handleReadException}），
 * 线程马上放出来，不再等这个慢客户端。
 */
public final class UploadPace {
  /** 传得太慢、太久：Tomcat 回 408、断开 */
  public static final class TooSlow extends SocketTimeoutException {
    private static final long serialVersionUID = 1L;

    TooSlow(String why) {
      super(why);
    }
  }

  private final long startNanos;
  private final long maxNanos;
  private final long graceNanos;
  private final long minBytesPerSecond;
  private long bytes;

  public UploadPace(long startNanos, long maxNanos, long graceNanos, long minBytesPerSecond) {
    this.startNanos = startNanos;
    this.maxNanos = maxNanos;
    this.graceNanos = graceNanos;
    this.minBytesPerSecond = minBytesPerSecond;
  }

  /** 又读到 n 个字节（n ≤ 0 表示这次没读到或读到头） */
  public void add(int n) {
    if (n > 0) bytes += n;
  }

  public long bytes() {
    return bytes;
  }

  /** now 时刻还能不能接着收；不能就抛 */
  public void check(long nowNanos) throws TooSlow {
    long elapsed = nowNanos - startNanos;
    if (elapsed > maxNanos) throw new TooSlow("上传超过 " + maxNanos / 1_000_000_000L + " 秒");
    if (elapsed > graceNanos && bytes * 1_000_000_000L < minBytesPerSecond * elapsed) {
      throw new TooSlow("上传平均速度低于 " + minBytesPerSecond + " 字节/秒");
    }
  }
}
