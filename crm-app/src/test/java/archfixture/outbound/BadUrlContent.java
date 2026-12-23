package archfixture.outbound;

/** 反例 Y3：URL.getContent（内部也会连出去） */
public class BadUrlContent {
  Object go(java.net.URL u) throws Exception {
    return u.getContent();
  }
}
