package archfixture.outbound;

import app.crm.common.outbound.OutboundGate;

/** 反例 X2：问的是"照常发"的常量，永远是 false */
public class BadSendConstant {
  Object go(java.net.http.HttpClient h, java.net.http.HttpRequest r) throws Exception {
    if (OutboundGate.SEND.recordOnly()) return null;
    return h.send(r, java.net.http.HttpResponse.BodyHandlers.discarding());
  }
}
