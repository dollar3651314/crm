package app.crm.kyc.web;

import jakarta.servlet.ServletException;
import java.io.IOException;
import java.util.function.LongSupplier;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;
import org.apache.coyote.ActionCode;
import org.apache.coyote.InputBuffer;
import org.apache.tomcat.util.net.ApplicationBufferHandler;

/**
 * 证件上传（{@code POST /api/portal/kyc}）的慢速保护（PR #29 第 2 轮 🟡2）。
 * <p>为什么在 Tomcat 这一层：multipart 是 Spring 进控制器之前、由 Tomcat 自己的 {@code Request.parseParts} 读的，
 * 读的是 Tomcat 内部的输入流，Servlet Filter 包一层 {@code HttpServletRequestWrapper} 管不到它。这里把这个请求底层的
 * {@link InputBuffer}（coyote 层，Tomcat 从连接上取请求体的地方）换成一层带计时的，请求结束换回原来的。
 * <p>规则见 {@link UploadPace}（总时长、过了宽限期后的平均速度）。Web 的 Nginx 也有 15 秒的"两次读之间"超时，那个管不住"每 14 秒发 1 个字节"，这里管。
 * <p>被 {@link KycUploadGuard} 回了 401 / 409 的请求，请求结束时告诉 Tomcat 不要再把剩下的请求体读完扔掉（swallow），直接关连接：
 * 慢客户端剩下的几十 MB 不再占着线程慢慢收。这里断掉的（408）Tomcat 自己就会关连接。
 */
public class SlowUploadValve extends ValveBase {
  static final String PATH = "/api/portal/kyc";

  private final long maxNanos;
  private final long graceNanos;
  private final long minBytesPerSecond;
  private final LongSupplier nanoTime;

  public SlowUploadValve(long maxSeconds, long graceSeconds, long minBytesPerSecond) {
    this(maxSeconds, graceSeconds, minBytesPerSecond, System::nanoTime);
  }

  SlowUploadValve(long maxSeconds, long graceSeconds, long minBytesPerSecond, LongSupplier nanoTime) {
    super(true);
    this.maxNanos = maxSeconds * 1_000_000_000L;
    this.graceNanos = graceSeconds * 1_000_000_000L;
    this.minBytesPerSecond = minBytesPerSecond;
    this.nanoTime = nanoTime;
  }

  static boolean applies(String method, String uri) {
    return "POST".equals(method) && PATH.equals(uri);
  }

  @Override
  public void invoke(Request request, Response response) throws IOException, ServletException {
    if (!applies(request.getMethod(), request.getDecodedRequestURI())) {
      getNext().invoke(request, response);
      return;
    }
    org.apache.coyote.Request coyote = request.getCoyoteRequest();
    InputBuffer original = coyote.getInputBuffer();
    coyote.setInputBuffer(new Paced(coyote, original, new UploadPace(nanoTime.getAsLong(), maxNanos, graceNanos, minBytesPerSecond), nanoTime));
    try {
      getNext().invoke(request, response);
    } finally {
      coyote.setInputBuffer(original);
      // 只在 KycUploadGuard 拒掉（回应已经发出去）时这样做：正常处理完的请求哪怕没读到最后的换行，也照常收尾，
      // 不然 Tomcat 会把它当出错的请求，把已经写好的 200 换成错误页
      if (request.getAttribute(KycUploadGuard.REJECTED) != null) coyote.action(ActionCode.DISABLE_SWALLOW_INPUT, null);
    }
  }

  /** 每读一次记账、查一次 */
  static final class Paced implements InputBuffer {
    private final org.apache.coyote.Request coyote;
    private final InputBuffer delegate;
    private final UploadPace pace;
    private final LongSupplier nanoTime;

    Paced(org.apache.coyote.Request coyote, InputBuffer delegate, UploadPace pace, LongSupplier nanoTime) {
      this.coyote = coyote;
      this.delegate = delegate;
      this.pace = pace;
      this.nanoTime = nanoTime;
    }

    @Override
    public int doRead(ApplicationBufferHandler handler) throws IOException {
      check();
      int n = delegate.doRead(handler);
      pace.add(n);
      if (n >= 0) check();
      return n;
    }

    private void check() throws UploadPace.TooSlow {
      try {
        pace.check(nanoTime.getAsLong());
      } catch (UploadPace.TooSlow e) {
        // 剩下的请求体不读了：不然 Tomcat 回完 408 还会按 maxSwallowSize（2 MB）把剩下的慢慢读完扔掉，线程照样被这个慢客户端占着
        coyote.action(ActionCode.DISABLE_SWALLOW_INPUT, null);
        throw e;
      }
    }

    @Override
    public int available() {
      return delegate.available();
    }
  }
}
