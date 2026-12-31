package app.crm.testsupport;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 平时跟着真实时间走、需要时能"按住"的时钟（crm-fixes-c#1）。
 *
 * <p>给"按真实时间收发、但某一步要卡在边界上"的用例用：例如 TopUP 回调时间戳差 300 秒的边界，用例先取当前秒、服务稍后再取，
 * 中间跨了一秒，差 301 就变成 300、被判有效（TopUpCallbackDbTest.badSignatureDoesNotCredit 偶发红）。
 * 用例在边界那一段 {@link #pinNow()}，服务和用例拿到的是同一刻；用完 {@link #release()}（@AfterEach 里也放一次）。
 * 和 {@link MutableClock} 的区别：MutableClock 一直停在设定的时刻，整个上下文的时间都不走；这个只在按住的那一段停。
 */
public final class PinnableClock extends Clock {
  private final AtomicReference<Instant> pinned = new AtomicReference<>();

  /** 按住在当前这一刻（截到毫秒，和 ClockConfig 的精度一致），返回这一刻 */
  public Instant pinNow() {
    Instant t = Instant.ofEpochMilli(System.currentTimeMillis());
    pinned.set(t);
    return t;
  }

  /** 放开，回到真实时间 */
  public void release() {
    pinned.set(null);
  }

  @Override
  public Instant instant() {
    Instant p = pinned.get();
    return p != null ? p : Instant.ofEpochMilli(System.currentTimeMillis());
  }

  @Override
  public ZoneId getZone() {
    return ZoneOffset.UTC;
  }

  @Override
  public Clock withZone(ZoneId zone) {
    return this;
  }
}
