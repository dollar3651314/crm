package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.admin.api.Perms;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * 第 6 批 B6-8 口径总核 AC-31-01 后端半：7 个预置角色逐个登录，{@code /api/admin/me} 返回的权限点、数据范围和说明书 31 第 2 节一致。
 * 期望值读 {@code web/admin/src/config/presetRoles.json}（说明书抄成的清单；前端 presetRoles.test.tsx 用同一份核菜单）。
 * 只读：每个角色建一个自己的员工、登录、读 /me，不改角色和权限点。
 */
class PresetRolesTest extends AdminTestSupport {
  static final Path LIST = Path.of("../web/admin/src/config/presetRoles.json");

  static JsonNode list() throws Exception {
    return JSON.readTree(Files.readString(LIST));
  }

  static Set<String> strings(JsonNode arr) {
    Set<String> out = new TreeSet<>();
    arr.forEach(n -> out.add(n.asString()));
    return out;
  }

  @Test
  @DisplayName("AC-31-01 7 个预置角色逐个登录：/api/admin/me 的权限点、数据范围、是不是超管都和说明书 31 第 2 节一致（超管 = 全部权限点，R-31-05）")
  void AC_31_01_预置角色逐个登录权限点和说明书一致() throws Exception {
    JsonNode l = list();
    Set<String> all = strings(l.get("all"));
    all.addAll(strings(l.get("void"))); // 超管 = 代码目录全部，含作废留号的 SP-06
    assertThat(l.get("roles")).hasSize(7);
    List<String> codes = new ArrayList<>();
    for (JsonNode r : l.get("roles")) {
      String code = r.get("code").asString();
      codes.add(code);
      Staff s = staff(code, "B68-" + code);
      JsonNode me = body(getAs("/api/admin/me", OFFICE_IP, login(s, OFFICE_IP)).andExpect(status().isOk()));
      Set<String> want = "ALL".equals(r.get("perms").asString("")) ? all : strings(r.get("perms"));
      assertThat(strings(me.get("perms"))).as(code + " 的权限点").isEqualTo(want);
      assertThat(me.get("dataScope").asString()).as(code + " 的数据范围").isEqualTo(r.get("dataScope").asString());
      assertThat(me.get("superAdmin").asBoolean()).as(code + " 是不是超管").isEqualTo("sa".equals(code));
    }
    assertThat(codes).as("预置角色就这 7 个").containsExactlyInAnyOrderElementsOf(
        jdbc.queryForList("SELECT code FROM role WHERE builtin = 1", String.class));
  }

  @Test
  @DisplayName("AC-31-01 权限点目录和说明书 31 第 2 节一致：编号一个不多一个不少（作废留号的 SP-06 单列），★ 高危一致（代码目录和 permission 表两处；XT-06 按已决定的 ★ 算）")
  void AC_31_01_权限点目录和星号和说明书一致() throws Exception {
    JsonNode l = list();
    Set<String> all = strings(l.get("all"));
    Set<String> star = strings(l.get("star"));
    star.addAll(strings(l.get("starByDecision"))); // XT-06：Amos 2026-12-11 同意标 ★，说明书还没同步
    Set<String> withVoid = new TreeSet<>(all);
    withVoid.addAll(strings(l.get("void")));
    assertThat(new TreeSet<>(Perms.CODES)).as("代码里的权限点目录 = 说明书的 + 作废留号的").isEqualTo(withVoid);
    Set<String> codeStar = new TreeSet<>();
    for (Perms.Perm p : Perms.ALL) if (p.highRisk() && all.contains(p.code())) codeStar.add(p.code());
    assertThat(codeStar).as("代码里的 ★").isEqualTo(star);
    assertThat(new TreeSet<>(jdbc.queryForList("SELECT code FROM permission WHERE high_risk = 1 AND code <> 'SP-06'", String.class)))
        .as("permission 表的 ★").isEqualTo(star);
  }
}
