package app.crm.mt5sim;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;

/**
 * 整个应用里的落盘（crm-demo-env#5）：配了 {@code mt5-sim.state-dir}（编排里是 MT5_SIM_STATE_DIR=/data）就接上三处（MT5、假邮箱、TopUP）、
 * 一秒内写盘；{@code crm sim-restore} 用的两个接口：缺哪些、按 crm 镜像补（参数不对 400、一个不补）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "mt5-sim.state-dir=${java.io.tmpdir}/sim-store-app-test")
@ActiveProfiles("test")
class SimStoreAppTest {
  @LocalServerPort
  int port;
  @Autowired
  SimStore store;
  @Autowired
  Mt5Sim sim;

  @Test
  void 配了目录_一秒内写盘_三处都在() throws Exception {
    SimClient c = new SimClient(port);
    long login = c.api("/api/user/add", "group", "real\\standard", "leverage", 100, "name", "Persist", "pass_main", "Main1234", "pass_investor", "Inv12345")
        .path("answer").path("Login").asLong();
    Path f = store.file();
    assertThat(store.enabled()).isTrue();
    long deadline = System.currentTimeMillis() + 5_000;
    while (System.currentTimeMillis() < deadline && !(Files.exists(f) && Files.readString(f).contains("\"login\":" + login))) Thread.sleep(100);
    JsonNode saved = SimStore.JSON.readTree(f.toFile());
    assertThat(saved.path("version").asInt()).isEqualTo(1);
    assertThat(saved.path("mt5").path("users").toString()).contains("\"login\":" + login);
    assertThat(saved.path("smtp").isObject()).as("test profile 有假邮箱").isTrue();
    assertThat(saved.path("topup").isObject()).as("test profile 有 TopUP 模拟器").isTrue();
  }

  @Test
  void 缺哪些_按镜像补_参数不对一个不补() throws Exception {
    SimClient c = new SimClient(port);
    c.sim("/sim/reset");
    long have = c.api("/api/user/add", "group", "real\\standard", "leverage", 100, "name", "Have", "pass_main", "Main1234", "pass_investor", "Inv12345")
        .path("answer").path("Login").asLong();
    JsonNode m = c.sim("/sim/demo/missing", "logins", List.of(have, 8000007L, 8000008L)).path("answer").path("missing");
    assertThat(m.toString()).isEqualTo("[8000007,8000008]");
    // 参数不对（杠杆不是数）→ 400、一个不补
    assertThatThrownBy(() -> c.sim("/sim/demo/restore-accounts", "accounts",
        List.of(Map.of("login", 8000007, "group", "real\\standard", "leverage", 200, "balance", "3086.50", "credit", "0"),
            Map.of("login", 8000008, "group", "real\\standard", "leverage", "x", "balance", "1", "credit", "0"))))
        .isInstanceOf(SimClient.HttpError.class).hasMessageContaining("HTTP 400");
    assertThatThrownBy(() -> c.sim("/sim/demo/missing", "logins", "8000007")).hasMessageContaining("HTTP 400");
    assertThat(sim.hasLogin(8000007L)).isFalse();
    JsonNode r = c.sim("/sim/demo/restore-accounts", "accounts",
        List.of(Map.of("login", 8000007, "group", "real\\standard", "leverage", 200, "balance", "3086.50", "credit", "0.00", "name", "restored"),
            Map.of("login", have, "group", "real\\standard", "leverage", 500, "balance", "999", "credit", "0")))
        .path("answer");
    assertThat(r.path("added").toString()).isEqualTo("[8000007]");
    assertThat(r.path("skipped").toString()).isEqualTo("[" + have + "]");
    JsonNode acc = c.api("/api/user/account/get", "login", 8000007).path("answer");
    assertThat(acc.path("Balance").asDouble()).isEqualTo(3086.5);
    assertThat(c.api("/api/user/get", "login", have).path("answer").path("Leverage").asInt()).as("已经在的不动").isEqualTo(100);
    assertThat(c.sim("/sim/demo/missing", "logins", List.of(have, 8000007L)).path("answer").path("missing").toString()).isEqualTo("[]");
    // crm-demo-env-review#4 🔴1：带 crm 见过的最大成交号 → behind；不带 = false；dealFloor 不对 → 400、号不动；空账号列表只抬号
    assertThat(c.sim("/sim/demo/missing", "logins", List.of(have), "dealFloor", 900).path("answer").path("behind").asBoolean()).isTrue();
    assertThat(c.sim("/sim/demo/missing", "logins", List.of(have)).path("answer").path("behind").asBoolean()).isFalse();
    assertThatThrownBy(() -> c.sim("/sim/demo/restore-accounts", "accounts", List.of(), "dealFloor", "x")).hasMessageContaining("HTTP 400");
    assertThatThrownBy(() -> c.sim("/sim/demo/restore-accounts", "accounts", List.of(), "dealFloor", -5)).hasMessageContaining("HTTP 400");
    assertThat(sim.countersBehind(900)).isTrue();
    JsonNode up = c.sim("/sim/demo/restore-accounts", "accounts", List.of(), "dealFloor", 900).path("answer");
    assertThat(up.path("nextDeal").asLong()).isEqualTo(901);
    assertThat(up.path("added").toString()).isEqualTo("[]");
    assertThat(c.sim("/sim/demo/missing", "logins", List.of(have), "dealFloor", 900).path("answer").path("behind").asBoolean()).isFalse();
  }
}
