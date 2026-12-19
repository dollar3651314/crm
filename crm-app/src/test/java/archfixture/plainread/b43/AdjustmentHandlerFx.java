package archfixture.plainread.b43;

import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalTypeHandler;
import app.crm.approval.api.Reviewer;
import java.util.List;

/**
 * 反例 1：外包 B4-3 第 1 轮 AdjustmentApprovalHandler#lockSubject 的原样（refs/precheck/b43r1，cd9c28f）。
 * 审批中心已经 peek 过审批单（快照定下），这里：普通读调账单 → lockRow（锁资金单后又普通读）→ 锁钱包 → 再普通读调账单。
 */
class AdjustmentHandlerFx implements ApprovalTypeHandler {
  AdjustmentRepoFx repo;
  AdjustmentServiceFx service;

  @Override
  public String type() {
    return "FX_ADJUSTMENT";
  }

  @Override
  public Object lockSubject(Approval a) {
    long id = Long.parseLong(a.refId());
    Object peek = repo.byFundTx(id);
    Object row = service.lockRow(id);
    repo.lockWallet(1L);
    Object detail = repo.byFundTx(id);
    return List.of(peek, row, detail);
  }

  @Override
  public List<Long> involvedCustomers(Approval a) {
    return List.of();
  }

  @Override
  public void onApproved(Approval a, Reviewer by, Object subject) {}

  @Override
  public boolean notifiesOwnResult() {
    return true;
  }
}

class AdjustmentServiceFx {
  TransferFx transfers;
  AdjustmentRepoFx repo;

  /** 锁住调账资金单，再普通读同一行（B4-3 的 AdjustmentService#lockRow） */
  Object lockRow(long id) {
    transfers.lock(id);
    return repo.row(id);
  }
}

class TransferFx {
  Db db;

  void lock(long id) {
    db.query("SELECT t.id FROM fund_tx t WHERE t.id = ? FOR UPDATE OF t", id); // LOCK-FUND
  }
}

class AdjustmentRepoFx {
  Db db;

  Object byFundTx(long id) {
    return db.query("SELECT t.id, t.customer_id, t.status, t.amount FROM fund_tx t JOIN customer c ON c.id = t.customer_id WHERE t.id = ?", id); // READ-DETAIL
  }

  Object row(long id) {
    return db.query("SELECT t.id, t.status, t.amount FROM fund_tx t WHERE t.id = ?", id); // READ-ROW
  }

  void lockWallet(long customerId) {
    db.query("SELECT w.id FROM wallet w WHERE w.customer_id = ? FOR UPDATE OF w", customerId);
  }
}
