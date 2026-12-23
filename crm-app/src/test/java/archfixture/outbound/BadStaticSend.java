package archfixture.outbound;

import app.crm.common.outbound.OutboundGate;

/** 反例 Y1：闸门是 static 字段 = SEND（注入不进来），问了也永远照常发 */
public class BadStaticSend {
  static final OutboundGate GATE = OutboundGate.SEND;

  Object go(java.net.http.HttpClient h, java.net.http.HttpRequest r) throws Exception {
    if (GATE.recordOnly()) return null;
    return h.send(r, java.net.http.HttpResponse.BodyHandlers.discarding());
  }
}
