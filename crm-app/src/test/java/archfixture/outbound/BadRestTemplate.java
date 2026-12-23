package archfixture.outbound;

/** 反例 Y2：用 RestTemplate 发（绕开 HttpClient 和闸门） */
public class BadRestTemplate {
  Object go(org.springframework.web.client.RestTemplate t) {
    return t.getForObject("http://example.test/", String.class);
  }
}
