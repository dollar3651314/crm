package archfixture.outbound;

/** OutboundGateUsedTest 的反例：发 HTTP 却没问闸门 */
public class BadSender {
  Object go(java.net.http.HttpClient h, java.net.http.HttpRequest r) throws Exception {
    return h.send(r, java.net.http.HttpResponse.BodyHandlers.discarding());
  }
}
