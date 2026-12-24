package archfixture.gapinsert.bad;

class RepoFx {
  Db db;

  void lockByCustomer(long customerId) {
    db.query("SELECT p.id FROM provider_callback p WHERE p.customer_id = ? FOR SHARE OF p", customerId); // LOCK-REPO
  }

  void insert(long customerId) {
    db.query("INSERT INTO provider_callback (event_id, customer_id) VALUES (?, ?)", "e", customerId); // INSERT-REPO
  }
}
