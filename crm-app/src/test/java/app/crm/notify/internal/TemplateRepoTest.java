package app.crm.notify.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * TemplateRepo：读当前版本是一条 SQL（PR #19 测试审查 🟢1：钉住"中英两行来自同一个快照"），只有死锁才当成"别人在同时保存"（🟢4）。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-template-repo")
@ActiveProfiles("test")
class TemplateRepoTest {
  @Autowired
  DataSource ds;
  @Autowired
  JdbcTemplate jdbc;

  static final String KEY = "E49_REBOUND";

  /** 第一条查询执行完之后（结果已经取回），用另一个连接插一个新版本（中英两行，文字和第 1 版一样）并提交 */
  JdbcTemplate racing(AtomicBoolean fired) {
    DataSource wrapped = (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {DataSource.class}, (p, m, a) -> {
      Object r = call(ds, m, a);
      if (!m.getName().equals("getConnection")) return r;
      Connection c = (Connection) r;
      c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
      return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Connection.class}, (p2, m2, a2) -> {
        Object st = call(c, m2, a2);
        if (!(st instanceof Statement s)) return st;
        Class<?> iface = m2.getReturnType();
        return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {iface}, (p3, m3, a3) -> {
          Object out = call(s, m3, a3);
          if (m3.getName().equals("executeQuery") && fired.compareAndSet(false, true)) bump();
          return out;
        });
      });
    });
    return new JdbcTemplate(wrapped);
  }

  private static Object call(Object target, java.lang.reflect.Method m, Object[] a) throws Throwable {
    try {
      return m.invoke(target, a);
    } catch (InvocationTargetException e) {
      throw e.getCause();
    }
  }

  void bump() {
    int v = jdbc.queryForObject("SELECT MAX(version) FROM notify_template WHERE template_key = ?", Integer.class, KEY);
    for (String lang : List.of("zh", "en")) {
      Map<String, Object> r = jdbc.queryForMap("SELECT subject, body FROM notify_template WHERE template_key = ? AND lang = ? AND version = 1", KEY, lang);
      jdbc.update("INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_at) VALUES (?, ?, ?, ?, ?, 'SYSTEM', UTC_TIMESTAMP(3))",
          KEY, lang, v + 1, r.get("subject"), r.get("body"));
    }
  }

  @Test
  @DisplayName("READ COMMITTED 下读的同时有人存了新版本：current() 拿到的中英两行版本一样（一条 SQL）；分两次查的写法会拿到新旧各一（检查不是空转）")
  void 中英来自同一个快照() {
    int v = jdbc.queryForObject("SELECT MAX(version) FROM notify_template WHERE template_key = ?", Integer.class, KEY);
    AtomicBoolean fired = new AtomicBoolean();
    Map<String, TemplateRepo.Row> cur = new TemplateRepo(racing(fired)).current(KEY);
    assertThat(fired).isTrue();
    assertThat(cur.get("zh").version()).isEqualTo(v);
    assertThat(cur.get("en").version()).isEqualTo(v);

    // 反例：先查中文、再查英文（两条 SQL），中间插了新版本 → 版本对不上
    AtomicBoolean fired2 = new AtomicBoolean();
    JdbcTemplate two = racing(fired2);
    String q = "SELECT MAX(version) FROM notify_template WHERE template_key = ? AND lang = ?";
    int zh = two.queryForObject(q, Integer.class, KEY, "zh");
    int en = two.queryForObject(q, Integer.class, KEY, "en");
    assertThat(en).isEqualTo(zh + 1);
  }

  /** 插入时抛给定错误码的 JdbcTemplate */
  static TemplateRepo failing(int code) {
    return new TemplateRepo(new JdbcTemplate() {
      @Override
      public int update(String sql, Object... args) {
        throw new CannotAcquireLockException("锁", new SQLException("锁", "40001", code));
      }
    });
  }

  @Test
  @DisplayName("死锁（1213）返回 false（调用方回 409 TEMPLATE_CHANGED）；等锁超时（1205）照常抛出，不当成模板被别人改了")
  void 只有死锁算并发保存() {
    assertThat(failing(1213).insert(KEY, "zh", 99, "s", "b", 1, LocalDateTime.now())).isFalse();
    assertThatThrownBy(() -> failing(1205).insert(KEY, "zh", 99, "s", "b", 1, LocalDateTime.now())).isInstanceOf(PessimisticLockingFailureException.class);
    assertThat(TemplateRepo.mysqlError(new RuntimeException(new IllegalStateException(new SQLException("x", "40001", 1213))))).isEqualTo(1213);
    assertThat(TemplateRepo.mysqlError(new RuntimeException("没有 SQLException"))).isZero();
  }
}
