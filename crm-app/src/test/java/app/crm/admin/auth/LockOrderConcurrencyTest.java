package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.admin.api.AdminContext;
import app.crm.common.error.BizException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 锁顺序机器检查（LockOrderTest）初跑查出的 B 类（Amos 2026-12-12 定改代码）：改角色、恢复员工以前是"员工行 → 角色权限点"，
 * 现在是"角色行 → 角色权限点 → 员工行"（StaffService.lockTarget 在锁员工行之前共享锁读权限点）。
 * 真并发：和"编辑这个角色、给它加 ★ 权限点"同时进行，两个方向各 5 轮（闸门卡角色行，先排队的先做）：不死锁、没有 500；
 * 编辑在前时改角色 / 恢复读到的是加了 ★ 之后的权限点（不是超管的操作人被拒 403 HIGH_RISK_ROLE），编辑在后时两个都成功。
 * 直接调服务层（和 StaffConcurrencyTest 的"两个超管同时互相改角色"一样），让两个事务真的同时争锁。
 * <p><b>这些用例只防回归，证明不了修复</b>（PR #24 联合审查 🟡2：审查在 staging 旧代码上跑，这里的用例也全过）：旧写法里重锁的是同一事务已经锁着的行，
 * 真并发碰不出死锁；旧写法由 {@code LockOrderTest}（锁顺序机器检查）拦。
 */
class LockOrderConcurrencyTest extends ConcurrencySupport {
  static final int ROUNDS = 5;

  @Autowired
  StaffService staffService;
  @Autowired
  RoleService roleService;

  @AfterEach
  void tearDown() {
    pool.shutdownNow();
  }

  static AdminContext ctx(Staff s, String roleCode, Set<String> perms) {
    return new AdminContext(s.id(), s.name(), s.email(), roleCode, perms, OFFICE_IP, "h", false);
  }

  /** 新建一个不带 ★ 的角色（超管建），返回角色号 */
  long newRole(AdminContext sa) {
    return roleService.create(sa, "锁序" + System.nanoTime() % 1_000_000_000L, "ALL", List.of("ZJ-01"), "锁顺序并发", true);
  }

  int version(long roleId) {
    return jdbc.queryForObject("SELECT version FROM role WHERE id = ?", Integer.class, roleId);
  }

  /** 跑一个服务层调用：成功 OK，业务拒绝返回错误码，别的异常返回类名 */
  static String run(Callable<?> c) {
    try {
      c.call();
      return "OK";
    } catch (BizException e) {
      return e.code();
    } catch (Exception e) {
      return e.getClass().getSimpleName();
    }
  }

  /** 闸门锁住角色行，first、second 依次排队，放开后各自的结果 */
  List<String> race2(long roleId, Callable<?> first, Callable<?> second) throws Exception {
    String[] out = new String[2];
    race("SELECT id FROM role WHERE id = ? FOR UPDATE", roleId, () -> {
      out[0] = run(first);
      return null;
    }, () -> {
      out[1] = run(second);
      return null;
    });
    return List.of(out[0], out[1]);
  }

  String roleCodeOf(long staffId) {
    return jdbc.queryForObject("SELECT r.code FROM staff s JOIN role r ON r.id = s.role_id WHERE s.id = ?", String.class, staffId);
  }

  long roleOf(long staffId) {
    return jdbc.queryForObject("SELECT role_id FROM staff WHERE id = ?", Long.class, staffId);
  }

  void changeRoleVsAddStar(boolean changeFirst) throws Exception {
    Staff sa = staff("sa", "LO-SA");
    AdminContext saCtx = ctx(sa, "sa", Set.of());
    Staff opStaff = staff("op", "LO-OP");
    // 不是超管、有 XT-01 的操作人：要判新角色带不带 ★（读角色权限点）
    AdminContext op = ctx(opStaff, "op", Set.of("XT-01"));
    for (int i = 0; i < ROUNDS; i++) {
      long r = newRole(saCtx);
      Staff t = staff("op", "LO-T");
      int v = version(r);
      Callable<?> change = () -> {
        staffService.changeRole(op, t.id(), r, "锁顺序并发", true);
        return null;
      };
      Callable<?> star = () -> {
        roleService.update(saCtx, r, v, jdbc.queryForObject("SELECT name FROM role WHERE id = ?", String.class, r), "ALL", List.of("ZJ-01", "XT-01"),
            "锁顺序并发", true);
        return null;
      };
      List<String> res = changeFirst ? race2(r, change, star) : race2(r, star, change);
      List<String> want = changeFirst ? List.of("OK", "OK") : List.of("OK", StaffService.HIGH_RISK_ROLE);
      assertThat(res).as("第 %d 轮（改角色%s）", i + 1, changeFirst ? "在前" : "在后").isEqualTo(want);
      assertThat(roleOf(t.id())).as("改角色只在它先做时生效").isEqualTo(changeFirst ? r : roleId("op"));
      assertThat(jdbc.queryForList("SELECT perm_code FROM role_permission WHERE role_id = ? ORDER BY perm_code", String.class, r)).containsExactly("XT-01", "ZJ-01");
    }
  }

  @Test
  @DisplayName("B 类：改角色（不是超管）在前、给新角色加 ★ 在后，5 轮：都成功，不死锁")
  void 改角色在前_加星在后() throws Exception {
    changeRoleVsAddStar(true);
  }

  @Test
  @DisplayName("B 类：给新角色加 ★ 在前、改角色（不是超管）在后，5 轮：改角色读到加 ★ 之后的权限点，403 HIGH_RISK_ROLE，不死锁")
  void 加星在前_改角色在后() throws Exception {
    changeRoleVsAddStar(false);
  }

  void restoreVsAddStar(boolean restoreFirst) throws Exception {
    Staff sa = staff("sa", "LO-SA");
    AdminContext saCtx = ctx(sa, "sa", Set.of());
    Staff opStaff = staff("op", "LO-OP");
    AdminContext op = ctx(opStaff, "op", Set.of("XT-01"));
    for (int i = 0; i < ROUNDS; i++) {
      long r = newRole(saCtx);
      Staff t = staff("op", "LO-R", "DISABLED");
      jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", r, t.id());
      // 激活过（用掉过邀请链接）才能恢复
      jdbc.update("INSERT INTO staff_invite (token_hash, staff_id, created_at, expires_at, used_at) VALUES (?, ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))",
          "lo" + System.nanoTime(), t.id());
      int v = version(r);
      Callable<?> restore = () -> {
        staffService.restore(op, t.id(), "锁顺序并发", true);
        return null;
      };
      Callable<?> star = () -> {
        roleService.update(saCtx, r, v, jdbc.queryForObject("SELECT name FROM role WHERE id = ?", String.class, r), "ALL", List.of("ZJ-01", "XT-01"),
            "锁顺序并发", true);
        return null;
      };
      List<String> res = restoreFirst ? race2(r, restore, star) : race2(r, star, restore);
      List<String> want = restoreFirst ? List.of("OK", "OK") : List.of("OK", StaffService.HIGH_RISK_ROLE);
      assertThat(res).as("第 %d 轮（恢复%s）", i + 1, restoreFirst ? "在前" : "在后").isEqualTo(want);
      assertThat(jdbc.queryForObject("SELECT status FROM staff WHERE id = ?", String.class, t.id())).isEqualTo(restoreFirst ? "ACTIVE" : "DISABLED");
    }
  }

  @Test
  @DisplayName("B 类：恢复员工（不是超管）在前、给他的角色加 ★ 在后，5 轮：都成功，不死锁")
  void 恢复在前_加星在后() throws Exception {
    restoreVsAddStar(true);
  }

  @Test
  @DisplayName("B 类：给角色加 ★ 在前、恢复员工（不是超管）在后，5 轮：恢复读到加 ★ 之后的权限点，403 HIGH_RISK_ROLE，不死锁")
  void 加星在前_恢复在后() throws Exception {
    restoreVsAddStar(false);
  }
}
