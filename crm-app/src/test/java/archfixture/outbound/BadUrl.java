package archfixture.outbound;

/** 反例：绕开 HttpClient 用 URL.openConnection */
public class BadUrl {
  Object go(java.net.URL u) throws Exception {
    return u.openConnection();
  }
}
