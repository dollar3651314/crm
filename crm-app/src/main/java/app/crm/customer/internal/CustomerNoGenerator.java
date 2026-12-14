package app.crm.customer.internal;

import app.crm.customer.api.CustomerNo;
import java.security.SecureRandom;
import org.springframework.stereotype.Component;

/** 生成客户号（{@link CustomerNo}）。单独一个类，测试能换成"先给一个已存在的号"来测撞号重试 */
@Component
public class CustomerNoGenerator {
  private static final SecureRandom RANDOM = new SecureRandom();

  public String next() {
    return CustomerNo.generate(RANDOM);
  }
}
