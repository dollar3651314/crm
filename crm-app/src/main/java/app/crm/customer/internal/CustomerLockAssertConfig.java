package app.crm.customer.internal;

import app.crm.customer.api.CustomerLocks;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;

/** 测试配置打开"写带客户外键的行之前本事务锁过这位客户"的运行时断言（{@link CustomerLocks}，#177 方向 B）；生产不开 */
@Configuration(proxyBeanMethods = false)
class CustomerLockAssertConfig {
  CustomerLockAssertConfig(@Value("${crm.lock-asserts:false}") boolean on) {
    CustomerLocks.enableAssertions(on);
  }
}
