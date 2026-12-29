package app.crm.common;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.common.docno.DocNo.Type;
import app.crm.common.docno.DocNoAllocator;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * 连真的 MySQL 8.4：Flyway 迁移能跑、单号并发取号不重复（技术方案 3.6、12.5）。
 * 本机先起数据库（见项目地图"本地开发"），CI 的 backend job 用 MySQL 服务容器。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-docno-db")
@ActiveProfiles("test")
class DocNoAllocatorDbTest {
  @Autowired
  DocNoAllocator alloc;
  @Autowired
  JdbcTemplate jdbc;

  @Test
  void 迁移跑完有单号表() {
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM flyway_schema_history WHERE success = 1", Integer.class)).isGreaterThanOrEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'doc_seq'",
        Integer.class)).isEqualTo(1);
  }

  @Test
  void 八个线程并发取号不重复_按天按类分开() throws Exception {
    // 取 doc_seq 里还没人用过的一天（以前随机挑 10 万天里的一天，同一个测试库连跑会撞上用过的日子，"从 000001 起"就红；crm-lock-index-check#1），
    // 用完删掉这一天的计数行
    LocalDate day = jdbc.queryForObject("SELECT GREATEST(COALESCE(MAX(server_day), '2300-01-01'), '2300-01-01') + INTERVAL 1 DAY FROM doc_seq", LocalDate.class);
    try {
      ExecutorService pool = Executors.newFixedThreadPool(8);
      List<Callable<String>> jobs = new ArrayList<>();
      for (int i = 0; i < 200; i++) jobs.add(() -> alloc.next(Type.W2M, day));
      List<String> nos = new ArrayList<>();
      for (Future<String> f : pool.invokeAll(jobs)) nos.add(f.get());
      pool.shutdown();
      assertThat(new HashSet<>(nos)).hasSize(200);
      assertThat(nos).allMatch(n -> n.startsWith("W2M-"));
      assertThat(alloc.next(Type.DEP, day)).endsWith("-000001");
      assertThat(alloc.next(Type.W2M, day)).endsWith("-000201");
    } finally {
      jdbc.update("DELETE FROM doc_seq WHERE server_day = ?", day);
    }
  }
}
