package archfixture.outbound;

/** 反例 N4（#160 复审）：通过接口 RestOperations 调（调用对象记的是接口，不是 RestTemplate） */
public class BadRestOperations {
  Object go(org.springframework.web.client.RestOperations ops) {
    return ops.getForObject("http://example.test/", String.class);
  }
}
