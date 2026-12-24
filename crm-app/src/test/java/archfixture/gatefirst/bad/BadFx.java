package archfixture.gatefirst.bad;

import org.springframework.transaction.annotation.Transactional;

/** 规则 19 反例：碰四张表的间隙之前没拿闸门行，都报 */
class BadFx {
  Db db;
  RepoFx repo;

  /** 在审登记按普通索引加锁读 */
  @Transactional
  public void scopeRange(long ib) {
    db.query("SELECT r.id FROM review_scope r WHERE r.ib_id = ? AND r.status = 'ACTIVE' FOR SHARE OF r", ib); // SCOPE-RANGE
  }

  /** 释放在审登记（IB 申请撤回 / 驳回以前的写法）：按普通索引改行 */
  @Transactional
  public void release(String no) {
    db.update("UPDATE review_scope SET status = 'RELEASED' WHERE order_type = 'IB_APPLY' AND order_no = ? AND status = 'ACTIVE'", no); // RELEASE
  }

  /** 方案绑定段按上级加锁读 */
  @Transactional
  public void bindingRange(long ib) {
    db.query("SELECT b.id FROM ib_plan_binding b WHERE b.ib_id = ? AND b.effective_to_mt5_utc IS NULL FOR UPDATE OF b", ib);
  }

  /** 链路额度版本：唯一键只等值一部分列（bottom_ib_id，缺 version_no） */
  @Transactional
  public void versionPartial(long bottom) {
    db.query("SELECT v.id FROM chain_quota_version v WHERE v.bottom_ib_id = ? FOR UPDATE OF v", bottom);
  }

  /** 改账号归属段（归属变更以前的写法）：按登录号改 */
  @Transactional
  public void attrUpdate(long login) {
    db.update("UPDATE account_attr_log SET effective_to_mt5_utc = NOW() WHERE login = ? AND effective_to_mt5_utc IS NULL", login);
  }

  /** 删在审登记 */
  @Transactional
  public void scopeDelete(long ib) {
    db.update("DELETE FROM review_scope WHERE ib_id = ?", ib);
  }

  /** 先锁间隙、后拿闸门：晚了 */
  @Transactional
  public void gateAfter(long login) {
    db.query("SELECT a.id FROM account_attr_log a WHERE a.login = ? FOR UPDATE OF a", login);
    db.query("SELECT g.id FROM review_scope_gate g WHERE g.id = 1 FOR UPDATE OF g");
  }

  /** 经 repo 间接 */
  @Transactional
  public void viaRepo(long login) {
    repo.lockSegments(login);
  }
}
