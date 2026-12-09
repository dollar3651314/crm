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
 *   retcode       不处理，HTTP 200 回 {"retcode": retcode}（"未登录"、"会话过期"这类，retcode 由测试写；默认 "1 Common error"【推断】）
 *   retcode_after 先处理（真的执行了），再回非 0 的 retcode（"返回非 0 码但其实执行了"）
 *   drop_after    先处理，再只发半截响应就断开（"执行后断连接"，调用方读响应时报错）
 *   unauthorized / session_expired  会话作废（见 Session）：这一次和之后所有 /api/ 调用都回 retcode，直到重新握手（auth/start → auth/answer）；
 *                 默认 retcode 分别是 "8 Not authorized"、"8 Session expired"【推断：真实码待 T1 实测】
 * path 是 Web API 路径（如 /api/trade/balance），"*" 表示所有 /api/ 路径（覆盖全部命令，含批量接口）。
 * skip：先放过前 skip 次命中再生效（例如分页第 2 页才断："翻页中途断"）。
 */
@Component
public class Faults {
  public record Fault(String path, String mode, long delayMs, int status, int remaining, String retcode, int skip) {}

  static final List<String> MODES = List.of("delay_before", "delay_after", "error", "duplicate", "retcode", "retcode_after", "drop_after",
      "unauthorized", "session_expired");

  private final List<Fault> faults = new ArrayList<>();

  public synchronized void add(Fault f) {
    if (f.path() == null || f.mode() == null || f.remaining() < 1) throw new Mt5Error(Mt5Error.PARAMS, "path、mode、times 必填");
    if (!MODES.contains(f.mode())) throw new Mt5Error(Mt5Error.PARAMS, "mode 不认识：" + f.mode());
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
      if (f.skip() > 0) {
        faults.set(i, new Fault(f.path(), f.mode(), f.delayMs(), f.status(), f.remaining(), f.retcode(), f.skip() - 1));
        return null;
      }
      if (f.remaining() <= 1) faults.remove(i);
      else faults.set(i, new Fault(f.path(), f.mode(), f.delayMs(), f.status(), f.remaining() - 1, f.retcode(), 0));
      return f;
    }
    return null;
  }

  static Fault fromJson(Map<String, Object> body) {
    Object times = body.getOrDefault("times", 1);
    Object delay = body.getOrDefault("delayMs", 0);
    Object mode = body.get("mode");
    Object status = body.getOrDefault("status", "error".equals(mode) ? 503 : 200);
    Object retcode = body.getOrDefault("retcode", switch (String.valueOf(mode)) {
      case "unauthorized" -> "8 Not authorized";
      case "session_expired" -> "8 Session expired";
      default -> "1 Common error";
    });
    Object skip = body.getOrDefault("skip", 0);
    return new Fault((String) body.get("path"), (String) mode, ((Number) delay).longValue(),
        ((Number) status).intValue(), ((Number) times).intValue(), retcode.toString(), ((Number) skip).intValue());
  }

}
