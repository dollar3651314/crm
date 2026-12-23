package archfixture.outbound;

/** 反例 N1（#160 复审）：HttpClient 的 WebSocket builder 连出去（不经 send / sendAsync） */
public class BadWebSocket {
  Object go(java.net.http.HttpClient h) {
    return h.newWebSocketBuilder().buildAsync(java.net.URI.create("ws://example.test/"), new java.net.http.WebSocket.Listener() {});
  }
}
