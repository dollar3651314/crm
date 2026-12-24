package archfixture.gatefirst.bad;

class RepoFx {
  Db db;

  void lockSegments(long login) {
    db.query("SELECT a.id FROM account_attr_log a WHERE a.login IN (?) FOR UPDATE OF a", login);
  }
}
