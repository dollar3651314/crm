package app.crm.mt5sim;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 人为制造的异常（POST /sim/faults 登记，DELETE /sim/faults 清空）。每条异常命中 times 次后自动失效。
 * mode：
 *   delay_before  先等 delayMs 毫秒再处理（调用方超时时，这笔没做）
 *   delay_after   先处理、再等 delayMs 毫秒才回（调用方超时时，这笔其实已经做了，最危险的情况）
 *   error         不处理，直接回 HTTP status（默认 503）
 *   duplicate     path 写 events：接下来 times 个事件每个投递两次
 * path 是 Web API 路径（如 /api/trade/balance），"*" 表示所有 /api/ 路径。
 */
@Component
public class Faults {
  public record Fault(String path, String mode, long delayMs, int status, int remaining) {}

  private final List<Fault> faults = new ArrayList<>();

  public synchronized void add(Fault f) {
    if (f.path() == null || f.mode() == null || f.remaining() < 1) throw new Mt5Error(Mt5Error.PARAMS, "path、mode、times 必填");
    if (!List.of("delay_before", "delay_after", "error", "duplicate").contains(f.mode())) throw new Mt5Error(Mt5Error.PARAMS, "mode 不认识：" + f.mode());
    faults.add(f);
  }

  public synchronized void clear() {
    faults.clear();
  }

  public synchronized List<Fault> list() {
    return List.copyOf(faults);
  }

  /** 取一条命中某个 Web API 路径的异常（命中一次 remaining 减一）。 */
  public synchronized Fault take(String path) {
    return take(f -> !"duplicate".equals(f.mode()) && ("*".equals(f.path()) || f.path().equals(path)));
  }

  public synchronized boolean takeEventDuplicate() {
    return take(f -> "duplicate".equals(f.mode()) && "events".equals(f.path())) != null;
  }

  private Fault take(java.util.function.Predicate<Fault> match) {
    for (int i = 0; i < faults.size(); i++) {
      Fault f = faults.get(i);
      if (!match.test(f)) continue;
      if (f.remaining() <= 1) faults.remove(i);
      else faults.set(i, new Fault(f.path(), f.mode(), f.delayMs(), f.status(), f.remaining() - 1));
      return f;
    }
    return null;
  }

  static Fault fromJson(Map<String, Object> body) {
    Object times = body.getOrDefault("times", 1);
    Object delay = body.getOrDefault("delayMs", 0);
    Object status = body.getOrDefault("status", 503);
    return new Fault((String) body.get("path"), (String) body.get("mode"), ((Number) delay).longValue(),
        ((Number) status).intValue(), ((Number) times).intValue());
  }

}
