package app.crm.common.outbound;

import app.crm.common.guard.NonProductionOnly;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 演练模式（{@code verify} profile，{@code crm restore --verify-only}）的"只记录、不发出"（第 7 批 B7-6；技术方案 13.6）：
 * TopUP、MT5 网关、外部心跳的每次请求只在内存里记一笔、写一行日志（{@code VERIFY-ONLY 未发出}），实际发出 0 次；邮件见 {@link RecordOnlyMailSender}。
 * 演练记录里"没发 TopUP"的断言 = 这里有这次尝试 + 防火墙出站拒绝日志 0 条。
 * <p>内存里最多留 {@link #MAX} 条（演练机只跑几小时、做完销毁；网关状态每 10 秒问一次也只占一条一条的位置）。生产里注册了这个类 → ProductionGuard 拒绝启动（{@link NonProductionOnly}）。
 */
@Component
@Profile("verify")
@NonProductionOnly
public class RecordOnlyOutbound implements OutboundGate {
  private static final Logger log = LoggerFactory.getLogger(RecordOnlyOutbound.class);
  static final int MAX = 1000;

  /** 一笔没发出的请求 */
  public record Attempt(Instant at, Channel channel, String method, String path, String ref) {}

  private final Deque<Attempt> attempts = new ArrayDeque<>();

  @Override
  public boolean recordOnly() {
    return true;
  }

  @Override
  public void record(Channel channel, String method, String path, String ref) {
    Attempt a = new Attempt(Instant.now(), channel, method, OutboundGate.pathOnly(path), ref == null ? "" : ref);
    synchronized (attempts) {
      if (attempts.size() >= MAX) attempts.removeFirst();
      attempts.addLast(a);
    }
    log.warn("VERIFY-ONLY 未发出：{} {} {}{}", a.channel(), a.method(), a.path(), a.ref().isEmpty() ? "" : "（" + a.ref() + "）");
  }

  /** 记下的尝试（从早到晚） */
  public List<Attempt> attempts() {
    synchronized (attempts) {
      return List.copyOf(attempts);
    }
  }

  /** 测试用：清空 */
  public void clear() {
    synchronized (attempts) {
      attempts.clear();
    }
  }
}
