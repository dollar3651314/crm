package archfixture.outbound;

import java.sql.DriverManager;

/** 反例 #162 复审 🟡A P3：DriverManager.getConnection 连任意 JDBC 地址（不经连接池配置） */
public class BadDriverManager {
  Object go() throws Exception {
    return DriverManager.getConnection("jdbc:mysql://example.test/db");
  }
}
