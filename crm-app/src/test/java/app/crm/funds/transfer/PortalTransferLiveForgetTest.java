package app.crm.funds.transfer;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import app.crm.common.error.BizException;
import app.crm.funds.api.AccountTransferOps;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxStatus;
import app.crm.funds.api.FundTxType;
import app.crm.identity.api.PortalCustomerId;
import app.crm.tradeacct.api.LiveCache;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 门户划转做完后丢掉交易账号页的实时数缓存（crm-regression-fix-b#1 第 6 项）：钱包 → MT5、MT5 → 钱包丢这个账号，互转丢两个账号；
 * 划转被拒（抛错）不丢。不起 Spring。
 */
class PortalTransferLiveForgetTest {
  final TransferService service = mock(TransferService.class);
  final AccountTransferService accounts = mock(AccountTransferService.class);
  final LiveCache live = mock(LiveCache.class);
  final PortalTransferController c = new PortalTransferController(service, accounts, live);

  @BeforeEach
  void session() {
    MockHttpServletRequest req = new MockHttpServletRequest();
    req.setAttribute(PortalCustomerId.ATTR, 42L);
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
  }

  @AfterEach
  void clear() {
    RequestContextHolder.resetRequestAttributes();
  }

  static FundTx tx(FundTxType type) {
    FundTx f = mock(FundTx.class);
    when(f.type()).thenReturn(type);
    when(f.status()).thenReturn(FundTxStatus.DONE);
    return f;
  }

  @Test
  @DisplayName("钱包 → MT5、MT5 → 钱包：做完丢这个账号的缓存；互转：两个账号都丢")
  void forgetsAfterTransfer() {
    FundTx w2m = tx(FundTxType.WALLET_TO_MT5);
    FundTx m2w = tx(FundTxType.MT5_TO_WALLET);
    FundTx parent = tx(FundTxType.TRANSFER_PARENT);
    when(service.walletToMt5(anyLong(), anyLong(), any(), anyString())).thenReturn(w2m);
    when(service.mt5ToWallet(anyLong(), anyLong(), any(), anyString())).thenReturn(m2w);
    when(accounts.submit(anyLong(), anyLong(), anyLong(), any(), anyString())).thenReturn(new AccountTransferOps.View(parent, 11L, 12L, null, null));
    c.walletToMt5(new PortalTransferController.TransferReq(8000008L, "500", "r1"));
    verify(live).forget(8000008L);
    c.mt5ToWallet(new PortalTransferController.TransferReq(8000009L, "1", "r2"));
    verify(live).forget(8000009L);
    c.accountToAccount(new PortalTransferController.AccountTransferReq(11L, 12L, "1", "r3"));
    verify(live).forget(11L);
    verify(live).forget(12L);
    verifyNoMoreInteractions(live);
  }

  @Test
  @DisplayName("划转被拒（抛错）：不丢缓存")
  void refusedKeepsCache() {
    when(service.walletToMt5(anyLong(), anyLong(), any(), anyString())).thenThrow(new BizException(409, "X", "x"));
    assertThatThrownBy(() -> c.walletToMt5(new PortalTransferController.TransferReq(8000008L, "500", "r1"))).isInstanceOf(BizException.class);
    verify(live, never()).forget(anyLong());
  }

  @Test
  @DisplayName("没有 MT5 余额改动的请求（参数不对）：不丢缓存")
  void badRequestKeepsCache() {
    assertThatThrownBy(() -> c.walletToMt5(new PortalTransferController.TransferReq(null, "1", "r"))).isInstanceOf(BizException.class);
    verify(live, never()).forget(anyLong());
    verifyNoMoreInteractions(live);
  }
}
