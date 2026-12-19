package archfixture.plainread.subject;

import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalTypeHandler;
import app.crm.approval.api.Reviewer;
import java.util.List;
import org.springframework.transaction.annotation.Transactional;

/** 反例：lockSubject 只用普通读拿业务单（状态、关联登录号）返回，业务单根本不加锁；审批中心已 peek 过，读到的是快照 */
class MtOwnerHandlerFx implements ApprovalTypeHandler {
  Db db;

  @Override
  public String type() {
    return "FX_OWNER";
  }

  @Override
  public Object lockSubject(Approval a) {
    return db.query("SELECT r.id, r.login, r.status FROM ib_owner_request r WHERE r.id = ?", a.refId()); // READ-SUBJECT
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

class Center {
  ApprovalTypeHandler h;
  Db db;

  @Transactional
  public void approve(Approval a) {
    Object subject = h.lockSubject(a);
    db.query("SELECT a.id FROM approval a WHERE a.id = ? FOR UPDATE OF a", a.id());
    h.onApproved(a, null, subject);
  }
}
