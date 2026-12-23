package archfixture.outbound;

/** OutboundGateUsedTest 的正例：先问闸门再发（lambda 里发也算在外层类头上） */
public class GoodSender {
  Object go(app.crm.common.outbound.OutboundGate g, java.net.http.HttpClient h, java.net.http.HttpRequest r) throws Exception {
    if (g.recordOnly()) return null;
    java.util.concurrent.Callable<Object> c = () -> h.send(r, java.net.http.HttpResponse.BodyHandlers.discarding());
    return c.call();
  }
}
