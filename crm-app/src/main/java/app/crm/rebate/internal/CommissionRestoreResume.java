package app.crm.rebate.internal;

import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.restore.api.RestoreResume;
import java.util.ArrayList;
import java.util.List;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/** 恢复确认后执行"已通过·等执行"的提佣（提佣转入主钱包，第 7 批 B7-4；R-43-05 ③，order 40）。核对不对的（RETRY）下一轮再来 */
@Component
class CommissionRestoreResume implements RestoreResume {
  private final CommissionWithdrawalService service;
  private final FundTxService funds;

  CommissionRestoreResume(@Lazy CommissionWithdrawalService service, FundTxService funds) {
    this.service = service;
    this.funds = funds;
  }

  @Override
  public int order() {
    return 40;
  }

  @Override
  public String group() {
    return COMMISSION;
  }

  @Override
  public String label() {
    return "提佣转入（已通过·等执行）";
  }

  @Override
  public List<Item> waiting() {
    List<Item> out = new ArrayList<>();
    for (Long id : service.waitingForRestore()) {
      FundTx f = funds.byId(id);
      if (f != null) out.add(new Item(id, f.txNo(), f.amount()));
    }
    return out;
  }

  @Override
  public Result run(long id) {
    return service.executeWaiting(id) ? Result.DONE : Result.SKIPPED;
  }
}
