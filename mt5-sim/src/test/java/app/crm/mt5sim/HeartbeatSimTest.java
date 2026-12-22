package app.crm.mt5sim;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

/** 假的外部心跳服务（crm 第 6 批 B6-7）：GET / POST 各算一次、按编号分开计、编号不合法 400、清空和 reset 都归零；控制接口关着时没有（ControlDisabledTest 那一套）。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "mt5-sim.smtp-port=-1")
@ActiveProfiles("test")
class HeartbeatSimTest {
  @LocalServerPort
  int port;

  @Test
  void 收心跳_按编号计_清空() throws Exception {
    SimClient c = new SimClient(port);
    c.call("DELETE", "/sim/heartbeats", null);
    assertThat(c.raw("/sim/heartbeat/staging").body()).isEqualTo("OK");
    assertThat(c.raw("/sim/heartbeat/staging").statusCode()).isEqualTo(200);
    var post = java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + port + "/sim/heartbeat/other"))
        .POST(java.net.http.HttpRequest.BodyPublishers.noBody()).build(), java.net.http.HttpResponse.BodyHandlers.ofString());
    assertThat(post.body()).isEqualTo("OK");
    assertThat(c.simGet("/sim/heartbeats").path("answer").path("counts").path("staging").asLong()).isEqualTo(2);
    assertThat(c.simGet("/sim/heartbeats").path("answer").path("counts").path("other").asLong()).isEqualTo(1);
    assertThat(c.status("/sim/heartbeat/bad.id")).isEqualTo(400);
    c.call("DELETE", "/sim/heartbeats", null);
    assertThat(c.simGet("/sim/heartbeats").path("answer").path("counts").size()).isZero();
    c.raw("/sim/heartbeat/staging");
    c.call("POST", "/sim/reset", Map.of());
    assertThat(c.simGet("/sim/heartbeats").path("answer").path("counts").size()).as("reset 也清心跳").isZero();
  }
}
