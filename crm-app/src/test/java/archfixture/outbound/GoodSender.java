package archfixture.outbound;

/** OutboundGateUsedTest 的正例：注入的闸门（字段，默认值是 SEND，只在字段初始化里读）先问再发；lambda 里发也算在外层类头上 */
public class GoodSender {
  private app.crm.common.outbound.OutboundGate gate = app.crm.common.outbound.OutboundGate.SEND;

  void setGate(app.crm.common.outbound.OutboundGate g) {
    this.gate = g;
  }

  Object go(java.net.http.HttpClient h, java.net.http.HttpRequest r) throws Exception {
    if (gate.recordOnly()) return null;
    java.util.concurrent.Callable<Object> c = () -> h.send(r, java.net.http.HttpResponse.BodyHandlers.discarding());
    return c.call();
  }
}
