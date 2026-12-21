package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.Perms;
import app.crm.approval.api.ApprovalCenter;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 角色管理（说明书 14 R-14-01～R-14-04、R-14-08，31 R-31-05、R-31-07；技术方案 8.2；第 1 批 D1）。都要 XT-01（★：原因必填、二次确认、审计标高危）。
 * <ul>
 *   <li>新建 / 编辑：名称唯一、按模块勾权限点、选数据范围（全部 / 本团队 / 名下）；"复制"是前端带出原角色的权限点和数据范围，走新建。</li>
 *   <li>★ 权限点只有超管能分（R-31-07）：别的有 XT-01 的人保存时，★ 权限点的集合必须和原来一样（不能加也不能去），否则 403、角色不变（AC-31-04）。</li>
 *   <li>带 ★ 的角色，数据范围只有超管能改（403 HIGH_RISK_SCOPE，Amos 12-10 默认③）。</li>
 *   <li>"超管"角色只能看：不能改、不能停用、不能去权限点（R-31-05、AC-14-52）；它的权限点按全部算，不在 role_permission 里。</li>
 *   <li>预置角色不能改名，权限点、数据范围可以改（原型 v6 编辑角色页）。</li>
 *   <li>两个超管同时改：按版本号，后保存的 409 ROLE_CHANGED"角色已被别人改过，请刷新"，不覆盖（AC-14-60）。</li>
 *   <li>停用：有员工在用（已邀请 + 在职）不让停用，提示人数（AC-14-51）；已停用的角色不能分给员工（StaffService.checkRole）。</li>
 *   <li>改了权限点：用这个角色的员工权限版本 +1，下一次请求按新权限并提示"权限已变更"（R-14-08）；加了权限点发安全类提醒（技术方案 8.2"加权限立即提醒"）。</li>
 * </ul>
 * 改了权限点后，用这个角色的员工手上已领取、新权限不能审的审批单同一事务释放（R-14-08；第 1 批 D2）：锁顺序 角色行 → 角色权限点 → 员工行（权限版本 +1 时锁上）→ 审批单。
 */
@Service
public class RoleService {
  static final Set<String> SCOPES = Set.of("ALL", "TEAM", "OWN");
  /** 作废的权限点（SP-06 出金二审，PR-5 单人审批）：编号保留，不能分给角色 */
  static final Set<String> VOID_PERMS = Set.of("SP-06");
  /** 权限点按编号前缀分模块（原型 v6 编辑角色页"按模块勾"） */
  static final Map<String, String> GROUPS = new LinkedHashMap<>();
  static {
    GROUPS.put("KH", "customer");
    GROUPS.put("SP", "approval");
    GROUPS.put("ZJ", "funds");
    GROUPS.put("FY", "rebate");
    GROUPS.put("IB", "ib");
    GROUPS.put("MT", "mt5");
    GROUPS.put("XS", "sales");
    GROUPS.put("FK", "risk");
    GROUPS.put("XT", "system");
  }

  private final StaffAuthRepo repo;
  private final Audit audit;
  private final TemplateMailer mail;
  private final Clock clock;
  private final ApprovalCenter approvals;

  RoleService(StaffAuthRepo repo, Audit audit, TemplateMailer mail, Clock clock, ApprovalCenter approvals) {
    this.repo = repo;
    this.approvals = approvals;
    this.audit = audit;
    this.mail = mail;
    this.clock = clock;
  }

  /** 能分给角色的权限点（按模块分组；★ = highRisk；当前员工不是超管时 ★ 的 assignable = false，前端勾选框灰掉） */
  public List<Map<String, Object>> catalog(AdminContext ctx) {
    List<Map<String, Object>> out = new ArrayList<>();
    for (Map.Entry<String, String> g : GROUPS.entrySet()) {
      List<Map<String, Object>> items = new ArrayList<>();
      for (Perms.Perm p : Perms.ALL) {
        if (!p.code().startsWith(g.getKey() + "-") || VOID_PERMS.contains(p.code())) continue;
        items.add(Map.of("code", p.code(), "name", p.name(), "highRisk", p.highRisk(), "assignable", !p.highRisk() || ctx.superAdmin()));
      }
      out.add(Map.of("group", g.getValue(), "perms", items));
    }
    return out;
  }

  private Map<String, Object> view(StaffAuthRepo.RoleFull r) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("id", r.id());
    m.put("code", r.code() == null ? "" : r.code());
    m.put("name", r.name());
    m.put("dataScope", r.dataScope());
    m.put("builtin", r.builtin());
    m.put("superAdmin", "sa".equals(r.code()));
    m.put("status", r.status());
    m.put("version", r.version());
    m.put("users", r.users());
    m.put("permCount", "sa".equals(r.code()) ? assignableCount() : repo.rolePerms(r.id()).size());
    return m;
  }

  static int assignableCount() {
    return (int) Perms.ALL.stream().filter(p -> !VOID_PERMS.contains(p.code())).count();
  }

  public List<Map<String, Object>> list() {
    return repo.roleList().stream().map(this::view).toList();
  }

  public Map<String, Object> detail(long id) {
    StaffAuthRepo.RoleFull r = repo.roleFull(id);
    if (r == null) throw new BizException(404, "NOT_FOUND", "没有这个角色");
    Map<String, Object> m = view(r);
    m.put("perms", "sa".equals(r.code()) ? Perms.ALL.stream().map(Perms.Perm::code).filter(c -> !VOID_PERMS.contains(c)).toList() : repo.rolePerms(id));
    return m;
  }

  /** 原因（{@link Reasons#check}：可以换行）+ 二次确认；返回整理好的原因 */
  private static String requireReason(String reason, boolean confirmed) {
    String r = Reasons.check(reason, "原因必填");
    if (!confirmed) throw new BizException(400, "CONFIRM_REQUIRED", "请先勾选二次确认");
    return r;
  }

  /** 校验并规范化：名称去首尾空格、1～64 字；数据范围三选一；权限点至少一个、都认识、不含作废的。一次报出全部问题（C56） */
  private static Set<String> validate(String name, String scope, Collection<String> perms) {
    Map<String, Object> errs = new LinkedHashMap<>();
    if (name == null || name.isBlank() || name.strip().length() > 64) errs.put("name", "角色名必填（最多 64 个字）");
    if (scope == null || !SCOPES.contains(scope)) errs.put("dataScope", "数据范围要选：全部 / 本团队 / 名下");
    Set<String> ps = new TreeSet<>();
    List<String> unknown = new ArrayList<>();
    if (perms != null) for (String p : perms) {
      if (p == null || !Perms.CODES.contains(p) || VOID_PERMS.contains(p)) unknown.add(String.valueOf(p));
      else ps.add(p);
    }
    if (!unknown.isEmpty()) errs.put("perms", "不认识的权限点：" + String.join("、", unknown));
    else if (ps.isEmpty()) errs.put("perms", "至少勾一个权限点");
    if (!errs.isEmpty()) throw new BizException(400, "ROLE_INVALID_INPUT", String.join("；", errs.values().stream().map(String::valueOf).toList()),
        Map.of("fields", errs));
    return ps;
  }

  private static Set<String> highRisk(Collection<String> perms) {
    Set<String> out = new TreeSet<>();
    for (String p : perms) if (Perms.BY_CODE.containsKey(p) && Perms.BY_CODE.get(p).highRisk()) out.add(p);
    return out;
  }

  private static BizException highRiskOnlySa(Collection<String> codes) {
    return new BizException(403, "HIGH_RISK_PERM", "★ 权限点只有超管能分给角色：" + String.join("、", codes), Map.of("perms", List.copyOf(codes)));
  }

  private Actor actor(AdminContext ctx) {
    return Actor.staff(ctx.staffId(), ctx.name());
  }

  private static Map<String, Object> snapshot(String name, String scope, Collection<String> perms) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("name", name);
    m.put("dataScope", scope);
    m.put("perms", List.copyOf(new TreeSet<>(perms)));
    return m;
  }

  /** 新建角色（"复制"也走这里）；返回角色号 */
  @Transactional
  public long create(AdminContext ctx, String name, String scope, List<String> perms, String reason, boolean confirmed) {
    Set<String> ps = validate(name, scope, perms);
    reason = requireReason(reason, confirmed);
    String n = name.strip();
    Set<String> hi = highRisk(ps);
    if (!ctx.superAdmin() && !hi.isEmpty()) throw highRiskOnlySa(hi);
    if (repo.roleNameTaken(n, 0)) throw nameTaken();
    long id;
    try {
      id = repo.insertRole(n, scope, ClockConfig.utc(clock));
    } catch (DuplicateKeyException dup) {
      throw nameTaken();
    }
    repo.setRolePerms(id, ps);
    audit.write(new Entry(actor(ctx), AdminAuthService.CATEGORY, "role", String.valueOf(id), "新建角色", null, snapshot(n, scope, ps), null, ctx.ip(),
        reason.strip(), true));
    if (!hi.isEmpty()) alertAdded(ctx, n, hi, reason);
    return id;
  }

  private static BizException nameTaken() {
    return new BizException(409, "ROLE_NAME_EXISTS", "已有同名角色", Map.of("fields", Map.of("name", "已有同名角色")));
  }

  /** 编辑角色：版本号对不上 → 409 ROLE_CHANGED（AC-14-60）；超管角色不能改；预置角色不能改名 */
  @Transactional
  public void update(AdminContext ctx, long id, int version, String name, String scope, List<String> perms, String reason, boolean confirmed) {
    StaffAuthRepo.RoleFull r = repo.roleForUpdate(id);
    if (r == null) throw new BizException(404, "NOT_FOUND", "没有这个角色");
    if ("sa".equals(r.code())) throw superAdminLocked();
    Set<String> ps = validate(name, scope, perms);
    reason = requireReason(reason, confirmed);
    if (r.version() != version) throw changed();
    String n = name.strip();
    if (r.builtin() && !n.equals(r.name())) throw new BizException(400, "PRESET_NAME", "预置角色不能改名，权限点和数据范围可以改",
        Map.of("fields", Map.of("name", "预置角色不能改名")));
    List<String> old = repo.rolePerms(id);
    Set<String> oldHi = highRisk(old), newHi = highRisk(ps);
    if (!ctx.superAdmin() && !oldHi.equals(newHi)) {
      Set<String> diff = new TreeSet<>(oldHi);
      diff.addAll(newHi);
      Set<String> both = new TreeSet<>(oldHi);
      both.retainAll(newHi);
      diff.removeAll(both);
      throw highRiskOnlySa(diff);
    }
    // 带 ★ 的角色，数据范围只有超管能改（Amos 12-10 默认③；以前 ★ 集合不变时非超管能把范围改成"全部"，PR #12 运维安全审查 🟡1）
    if (!ctx.superAdmin() && !oldHi.isEmpty() && !r.dataScope().equals(scope)) {
      throw new BizException(403, "HIGH_RISK_SCOPE", "带 ★ 权限点的角色，数据范围只有超管能改",
          Map.of("fields", Map.of("dataScope", "带 ★ 权限点的角色，数据范围只有超管能改")));
    }
    if (!n.equals(r.name()) && repo.roleNameTaken(n, id)) throw nameTaken();
    try {
      if (!repo.updateRole(id, version, n, scope)) throw changed();
    } catch (DuplicateKeyException dup) {
      throw nameTaken();
    }
    repo.setRolePerms(id, ps);
    boolean permsChanged = !new TreeSet<>(old).equals(ps) || !r.dataScope().equals(scope);
    int released = 0;
    if (permsChanged) {
      repo.bumpPermVersionOfRole(id);
      java.util.function.Predicate<String> still = ApprovalAdminService.canReview(false, ps);
      // 这个角色下所有人手上的单一次按单号锁住（不按员工逐个：会和批量领取顺序相反、死锁，PR #17 测试审查 🟡1）
      released = approvals.releaseClaimsOf(repo.staffIdsOfRole(id), still, actor(ctx), ctx.ip(), ApprovalCenter.WHY_PERM_CHANGED);
    }
    Map<String, Object> after = snapshot(n, scope, ps);
    if (released > 0) after.put("approvalsReleased", released);
    audit.write(new Entry(actor(ctx), AdminAuthService.CATEGORY, "role", String.valueOf(id), "编辑角色", snapshot(r.name(), r.dataScope(), old),
        after, null, ctx.ip(), reason.strip(), true));
    Set<String> added = new LinkedHashSet<>(ps);
    added.removeAll(old);
    if (!added.isEmpty()) alertAdded(ctx, n, added, reason);
  }

  private static BizException changed() {
    return new BizException(409, "ROLE_CHANGED", "角色已被别人改过，请刷新");
  }

  private static BizException superAdminLocked() {
    return new BizException(409, "SUPER_ADMIN_ROLE_LOCKED", "\"超管\"角色拥有全部权限点：不能删、不能停用、不能去掉权限点");
  }

  /** 停用 / 启用角色：超管角色不能停用；有员工在用（已邀请 + 在职）不让停用（AC-14-51） */
  @Transactional
  public void setStatus(AdminContext ctx, long id, int version, boolean enable, String reason, boolean confirmed) {
    StaffAuthRepo.RoleFull r = repo.roleForUpdate(id);
    if (r == null) throw new BizException(404, "NOT_FOUND", "没有这个角色");
    if ("sa".equals(r.code())) throw superAdminLocked();
    reason = requireReason(reason, confirmed);
    if (r.version() != version) throw changed();
    String to = enable ? "ACTIVE" : "DISABLED";
    if (to.equals(r.status())) throw new BizException(409, "ROLE_STATUS_SAME", enable ? "这个角色已经是启用的" : "这个角色已经停用了");
    if (!enable) {
      int users = repo.roleUsers(id);
      if (users > 0) throw new BizException(409, "ROLE_IN_USE", "先把 " + users + " 位员工换成别的角色", Map.of("n", users));
    }
    if (!repo.setRoleStatus(id, version, to)) throw changed();
    audit.write(new Entry(actor(ctx), AdminAuthService.CATEGORY, "role", String.valueOf(id), enable ? "启用角色" : "停用角色", Map.of("status", r.status()),
        Map.of("status", to), null, ctx.ip(), reason.strip(), true));
  }

  private void alertAdded(AdminContext ctx, String role, Collection<String> added, String reason) {
    mail.alert(TemplateKey.ROLE_PERMS, MailVars.of().put("operator", ctx.name()).put("role", role).put("perms", String.join("、", added), String.join(", ", added))
        .put("reason", reason.strip()));
  }
}
