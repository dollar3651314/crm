package app.crm.funds.withdraw;

import app.crm.restore.api.RestoreResume;
import java.util.ArrayList;
import java.util.List;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/**
 * 恢复确认后发标了再发的出金（第 7 批 B7-4；R-43-05 ③，order 50，最后一组）。挡确认的单（还在待财务确认、核对页没核完）也由这一组报：
 * 只调 B7-3 的 {@link RestoreCheckService#unfinished}，不自己查核对表。
 */
@Component
class PayoutRestoreResume implements RestoreResume {
  private final WithdrawalPayoutService payouts;
  private final WithdrawalRepo repo;
  private final RestoreCheckService checks;

  PayoutRestoreResume(@Lazy WithdrawalPayoutService payouts, WithdrawalRepo repo, @Lazy RestoreCheckService checks) {
    this.payouts = payouts;
    this.repo = repo;
    this.checks = checks;
  }

  @Override
  public int order() {
    return 50;
  }

  @Override
  public String group() {
    return PAYOUT;
  }

  @Override
  public String label() {
    return "出金（核对后标了再发的）";
  }

  @Override
  public List<Item> waiting() {
    List<Item> out = new ArrayList<>();
    for (Long id : payouts.restoreResendIds()) {
      WithdrawalRepo.Row r = repo.byId(id);
      if (r != null) out.add(new Item(id, r.txNo(), r.amount()));
    }
    return out;
  }

  /** 标了再发、还在挂起中（风控 / 欠款 / 冲正）：挂起解除后由执行任务发，预览里单列、不计入合计 */
  @Override
  public List<Item> held() {
    List<Item> out = new ArrayList<>();
    for (Long id : payouts.restoreResendHeldIds()) {
      WithdrawalRepo.Row r = repo.byId(id);
      if (r != null) out.add(new Item(id, r.txNo(), r.amount()));
    }
    return out;
  }

  @Override
  public Result run(long id) {
    return payouts.resendAfterRestore(id) ? Result.SENT : Result.SKIPPED;
  }

  @Override
  public List<String> blockers() {
    return checks.unfinished();
  }
}
