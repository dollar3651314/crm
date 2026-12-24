package archfixture.gatefirst.bad;

class GatedHandler implements Handler {
  Db db;

  @Override
  public void lock() {
    db.query("SELECT g.id FROM review_scope_gate g WHERE g.id = 1 FOR UPDATE OF g");
  }

  @Override
  public void apply(long login) {
    db.update("UPDATE account_attr_log SET effective_to_mt5_utc = NOW() WHERE login = ? AND effective_to_mt5_utc IS NULL", login);
  }
}
