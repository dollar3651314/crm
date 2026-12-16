package app.crm.customer.internal;

import app.crm.customer.api.CustomerNo;
import java.security.SecureRandom;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/**
 * 生成客户号（{@link CustomerNo}）。随机源只许是 {@link SecureRandom}（CustomerNoRandomSourceTest 守：customer 包里不许出现
 * java.util.Random、ThreadLocalRandom、SplittableRandom、Math.random、RandomGenerator.getDefault / of，这个类的随机源字段只许是 SecureRandom）。
 */
@Component
public class CustomerNoGenerator {
  private static final SecureRandom RANDOM = new SecureRandom();
  /** 测试用的替换入口（PR #31 审查 🟢3）：只对当前线程生效，包内可见（别的包的业务代码调不到）；不设就是真随机 */
  private static final ThreadLocal<Supplier<String>> TEST_OVERRIDE = new ThreadLocal<>();

  public String next() {
    Supplier<String> o = TEST_OVERRIDE.get();
    return o != null ? o.get() : CustomerNo.generate(RANDOM);
  }

  /** 只给测试用：当前线程接下来按 {@code next} 出号，直到 close（写在 try-with-resources 里） */
  static Restore overrideForTest(Supplier<String> next) {
    TEST_OVERRIDE.set(next);
    return TEST_OVERRIDE::remove;
  }

  /** {@link #overrideForTest} 的还原句柄（close 不抛受检异常） */
  interface Restore extends AutoCloseable {
    @Override
    void close();
  }
}
