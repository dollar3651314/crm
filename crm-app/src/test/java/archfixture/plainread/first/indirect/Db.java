package archfixture.plainread.first.indirect;

/** 夹具里的数据库：只为了让 SQL 字符串出现在方法里 */
class Db {
  java.util.List<Object> query(String sql, Object... args) {
    return java.util.List.of();
  }

  Long count(String sql, Object... args) {
    return 0L;
  }
}
