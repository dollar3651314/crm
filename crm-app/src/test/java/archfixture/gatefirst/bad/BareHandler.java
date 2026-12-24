package archfixture.gatefirst.bad;

/** 不拿闸门的实现：另一个实现里拿的闸门不算 */
class BareHandler implements Handler {
  Db db;

  @Override
  public void lock() {
    db.query("SELECT c.id FROM customer c WHERE c.id = 1 FOR UPDATE OF c");
  }

  @Override
  public void apply(long login) {
    db.update("UPDATE review_scope SET status = 'RELEASED' WHERE ib_id = ?", login);
  }
}
