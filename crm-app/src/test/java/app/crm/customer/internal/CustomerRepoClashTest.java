package app.crm.customer.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLIntegrityConstraintViolationException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

/** 撞号判断只认"以客户号唯一键结尾"的驱动消息（PR-③ 方案 6.3.1，B0）。不连库；真 MySQL 的消息格式见 CustomerNoClashTest。 */
class CustomerRepoClashTest {
  static DuplicateKeyException dup(String driverMessage) {
    return new DuplicateKeyException("PreparedStatementCallback; " + driverMessage, new SQLIntegrityConstraintViolationException(driverMessage));
  }

  @Test
  @DisplayName("B0 撞客户号唯一键才算撞号")
  void 客户号唯一键() {
    assertThat(CustomerRepo.clashedOnCustomerNo(dup("Duplicate entry 'C8M3QZ7KD2X6' for key 'customer.uk_customer_no'"))).isTrue();
  }

  @Test
  @DisplayName("B0 撞邮箱唯一键不算撞号，邮箱里写上 'customer.uk_customer_no' 也不算（不然邮箱已注册会变成重试 5 次回 500）")
  void 邮箱唯一键() {
    assertThat(CustomerRepo.clashedOnCustomerNo(dup("Duplicate entry 'a@b.test' for key 'customer.uk_customer_email'"))).isFalse();
    assertThat(CustomerRepo.clashedOnCustomerNo(dup("Duplicate entry 'x for key 'customer.uk_customer_no'@b.test' for key 'customer.uk_customer_email'")))
        .isFalse();
  }

  @Test
  @DisplayName("B0 只看驱动的 SQLException：Spring 包装层的消息里出现这串不算")
  void 只看驱动异常() {
    var e = new DuplicateKeyException("x for key 'customer.uk_customer_no'", new SQLIntegrityConstraintViolationException("for key 'customer.uk_customer_email'"));
    assertThat(CustomerRepo.clashedOnCustomerNo(e)).isFalse();
    assertThat(CustomerRepo.clashedOnCustomerNo(new DuplicateKeyException("no cause"))).isFalse();
  }
}
