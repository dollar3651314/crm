package archfixture.outbound;

/** 反例 Y2：用 RestClient 发 */
public class BadRestClient {
  Object go() {
    return org.springframework.web.client.RestClient.create();
  }
}
