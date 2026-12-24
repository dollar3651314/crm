package app.crm.funds.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * crm-wallet-odku-deadlock#1：入账前（事务外）确保钱包在。两个钱包都在 → 不写（不 ODKU：事务外 ODKU 的外键检查也要等客户行锁，会改变排队顺序）；
 * 缺 → 建；在事务里调 → 抛（事务里 ODKU 撞已有钱包会在钱包主键 supremum 上留锁，两个事务的第二句 ODKU 互等 → 1213）
 */
class WalletEnsureTest {
  final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  final WalletRepo repo = new WalletRepo(jdbc, Clock.fixed(Instant.parse("2026-12-24T00:00:00Z"), ZoneOffset.UTC));

  @AfterEach
  void clear() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
  }

  private void walletsExisting(int n) {
    when(jdbc.queryForObject(anyString(), eq(Integer.class), any(), any(), any())).thenReturn(n);
  }

  @Test
  @DisplayName("两个钱包都在：只读一次，不写")
  void bothExistNoWrite() {
    walletsExisting(2);
    repo.ensureBoth(7L);
    verify(jdbc, never()).update(anyString(), any(Object[].class));
  }

  @Test
  @DisplayName("缺钱包：两句 ODKU 建主钱包、佣金钱包（幂等）")
  void missingCreates() {
    walletsExisting(1);
    repo.ensureBoth(7L);
    verify(jdbc, times(2)).update(anyString(), any(Object[].class));
  }

  @Test
  @DisplayName("在事务里调：抛错，不读不写")
  void insideTxRefused() {
    TransactionSynchronizationManager.setActualTransactionActive(true);
    assertThatThrownBy(() -> repo.ensureBoth(7L)).isInstanceOf(IllegalStateException.class).hasMessageContaining("事务外");
    verify(jdbc, never()).queryForObject(anyString(), eq(Integer.class), any(), any(), any());
    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
  }
}
