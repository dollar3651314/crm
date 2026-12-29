package app.crm.mtsync;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.mtsync.api.MtSync;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * B2-8 性能冒烟：4000 个账号连续同步 3 轮，每轮 ≤ 90 秒（技术方案 04-3）。
 * 本机用假网关（只回目录数据）+ 真 MySQL 8.4；真实 MT5 网关的耗时见交付说明。结果打印到 stdout。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-perf", "mt.gateway.token=test-token", "crm.mt.sync-initial-delay-ms=3600000"})
@ActiveProfiles("test")
@app.crm.arch.RestoresSharedRows({"mt_group", "mt_symbol"})
class MtSyncPerfTest {
  static final int ACCOUNTS = 4000;
  static final HttpServer SERVER;

  static {
    try {
      SERVER = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    SERVER.createContext("/internal/mt5/call", MtSyncPerfTest::handle);
    SERVER.start();
  }

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry r) {
    r.add("CRM_GATEWAY_URL", () -> "http://127.0.0.1:" + SERVER.getAddress().getPort());
  }

  private static void handle(HttpExchange ex) throws IOException {
    String body = new String(ex.getRequestBody().readNBytes(1 << 20), StandardCharsets.UTF_8);
    String out;
    if (body.contains("group/get")) {
      out = "{\"outcome\":\"DONE\",\"retcode\":\"0\",\"answer\":[\"real\\\\standard\"]}";
    } else if (body.contains("symbol/total")) {
      out = "{\"outcome\":\"DONE\",\"retcode\":\"0\",\"answer\":1}";
    } else if (body.contains("symbol/next")) {
      out = "{\"outcome\":\"DONE\",\"retcode\":\"0\",\"answer\":{\"Symbol\":\"EURUSD\",\"Description\":\"Euro\",\"Path\":\"Forex\",\"Digits\":5}}";
    } else if (body.contains("user/logins")) {
      StringBuilder b = new StringBuilder("{\"outcome\":\"DONE\",\"retcode\":\"0\",\"answer\":[");
      for (int i = 0; i < ACCOUNTS; i++) {
        if (i > 0) b.append(',');
        b.append(8_400_000 + i);
      }
      out = b.append("]}").toString();
    } else {
      // user/get_batch：按请求里的 login 列表回，余额固定，保证第二轮没有变更
      String login = between(body, "\"login\":\"", "\"");
      StringBuilder b = new StringBuilder("{\"outcome\":\"DONE\",\"retcode\":\"0\",\"answer\":[");
      if (login != null && !login.isEmpty()) {
        String[] ids = login.split(",");
        for (int i = 0; i < ids.length; i++) {
          if (i > 0) b.append(',');
          b.append("{\"Login\":").append(ids[i].strip()).append(",\"Group\":\"real\\\\standard\",\"Leverage\":100,\"Balance\":1000.00,\"Credit\":0}")
              .append("");
        }
      }
      out = b.append("]}").toString();
    }
    byte[] bytes = out.getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().add("Content-Type", "application/json");
    ex.sendResponseHeaders(200, bytes.length);
    ex.getResponseBody().write(bytes);
    ex.close();
  }

  private static String between(String s, String a, String b) {
    int i = s.indexOf(a);
    if (i < 0) return null;
    int j = s.indexOf(b, i + a.length());
    return j < 0 ? null : s.substring(i + a.length(), j);
  }

  @Autowired
  MtSync sync;
  @Autowired
  JdbcTemplate jdbc;

  /** 用例开始前 mt_sync_run 的最大 id：跑完删掉本类的几轮（同步按 SCHEDULE 记，不是 PERF；留着的话别的类看到"上次成功 4000 个"） */
  long runsBefore;

  @BeforeEach
  void setUp() {
    runsBefore = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM mt_sync_run", Long.class);
    jdbc.update("DELETE FROM mt_change WHERE login >= 8400000 AND login < 8500000");
    jdbc.update("DELETE FROM mt_account WHERE login >= 8400000 AND login < 8500000");
    List<Object[]> rows = new ArrayList<>();
    for (int i = 0; i < ACCOUNTS; i++) {
      rows.add(new Object[] {8_400_000L + i, "real\\standard", 100, LocalDateTime.now()});
    }
    jdbc.batchUpdate("INSERT INTO mt_account (login, group_name, leverage, balance, credit, status, synced_at) VALUES (?,?,?,1000.00,0,'ACTIVE',?)", rows);
  }

  @AfterEach
  void tearDown() {
    jdbc.update("DELETE FROM mt_change WHERE login >= 8400000 AND login < 8500000");
    jdbc.update("DELETE FROM mt_account WHERE login >= 8400000 AND login < 8500000");
    jdbc.update("DELETE FROM mt_sync_run WHERE id > ?", runsBefore);
  }

  @Test
  @DisplayName("4000 账号同步 3 轮，每轮 ≤ 90 秒")
  void threeRoundsUnder90s() {
    for (int round = 1; round <= 3; round++) {
      long t0 = System.nanoTime();
      MtSync.Run run = sync.sync("PERF");
      long ms = (System.nanoTime() - t0) / 1_000_000;
      System.out.printf("B2-8 性能冒烟 第 %d 轮：账号 %d，用时 %d ms%n", round, run.accounts(), ms);
      assertThat(run.result()).isEqualTo("OK");
      assertThat(run.accounts()).isEqualTo(ACCOUNTS);
      assertThat(ms).isLessThan(90_000);
      assertThat(run.changes()).as("稳定后每轮变更数应为 0").isZero();
    }
  }
}
