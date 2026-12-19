package archfixture.plainread.b43;

import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalTypeHandler;
import org.springframework.transaction.annotation.Transactional;

/** 审批中心的样子（ApprovalCenter#lock）：先普通读看一眼审批单（快照在这里定下），再调 lockSubject，再锁审批单 */
class Center {
  ApprovalRepoFx repo;
  ApprovalTypeHandler h;

  @Transactional
  public void approve(long id) {
    Approval peek = repo.peek(id);
    Object subject = h.lockSubject(peek);
    Approval a = repo.lockForUpdate(id);
    h.onApproved(a, null, subject);
  }
}

class ApprovalRepoFx {
  Db db;

  Approval peek(long id) {
    db.query("SELECT a.id, a.type, a.ref_id FROM approval a WHERE a.id = ?", id);
    return null;
  }

  Approval lockForUpdate(long id) {
    db.query("SELECT a.id, a.status FROM approval a WHERE a.id = ? FOR UPDATE OF a", id);
    return null;
  }
}
