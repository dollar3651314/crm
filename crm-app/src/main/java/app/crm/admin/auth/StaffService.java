package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.Perms;
import app.crm.approval.api.ApprovalCenter;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.email.EmailOwners;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.common.web.DataScope;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 员工页（说明书 14：R-14-05、R-14-06、R-14-11；AC-14-54、55、63、64）：员工列表和详情、新建员工发邀请、重发邀请、首位超管（服务器命令）。
 * <ul>
 *   <li>新建、重发要 XT-01（★：原因必填、二次确认，审计标高危）。"超管"角色只有超管能给（不让有 XT-01 的人事给自己造一个超管，【推断】，见项目地图第 20 条）。</li>
 *   <li>销售、销售主管要选团队（R-14-05；团队 V43，第 5 批我方先给第 7 项）：新建时带 teamId（写第一段，不设起点），改成这两个角色时本人要已有团队；
 *       换团队按生效时刻函数关旧段开新段（{@link #setTeam}）。</li>
 *   <li>邀请链接 72 小时，只存令牌的 SHA-256；重发时旧链接作废。链接放在网址的 # 后面（浏览器不把它发给服务器，不进访问日志）。</li>
 * </ul>
 */
@Service
public class StaffService {
  public static final Duration INVITE_TTL = Duration.ofHours(72);
  /**
   * 收件人邮箱只收 ASCII 可打印字符（U+0021～U+007E，不含空格；PR #16 测试审查 🟢5：以前 [^@\\s] 只排除 ASCII 空白，
   * U+0085、U+2028、U+202E 这类字能写进 to_addr，信发不出去或者显示成别的）
   */
  static final Pattern EMAIL = Pattern.compile("[!-?A-~]{1,64}@[!-?A-~]+\\.[!-?A-~]+");
  private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

  private final StaffAuthRepo repo;
  private final Audit audit;
  private final TemplateMailer mail;
  private final Clock clock;
  private final String publicUrl;
  private final ApprovalCenter approvals;
  private final EmailOwners owners;
  private final TeamRepo teams;
  private final app.crm.common.time.EffectiveTime effective;
  /** 改目标员工（恢复、禁用、改角色、设团队）的事务：目标在事务外先看一眼（{@link #peek}），事务第一句就是加锁（LockOrder 规则 15 #4） */
  private final TransactionTemplate tx;

  StaffService(StaffAuthRepo repo, Audit audit, TemplateMailer mail, Clock clock, @Value("${crm.admin.public-url:}") String publicUrl, ApprovalCenter approvals,
      EmailOwners owners, TeamRepo teams, app.crm.common.time.EffectiveTime effective, PlatformTransactionManager txm) {
    this.tx = new TransactionTemplate(txm);
    this.teams = teams;
    this.effective = effective;
    this.repo = repo;
    this.owners = owners;
    this.approvals = approvals;
    this.audit = audit;
    this.mail = mail;
    this.clock = clock;
    this.publicUrl = publicUrl == null ? "" : publicUrl.strip().replaceAll("/+$", "");
  }

  private LocalDateTime now() {
    return ClockConfig.utc(clock);
  }

  static String wall(LocalDateTime utc) {
    return utc == null ? null : ServerTime.toWall(utc.toInstant(ZoneOffset.UTC)).format(MINUTE);
  }

  /** 列表、详情里的一行（时间按服务器时间到分钟）。2FA 重置后：24 小时内 resetPending（待重新绑定），过了 resetExpired（已作废，要再重置一次；R-14-11） */
  Map<String, Object> view(StaffAuthRepo.StaffRow r) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("id", r.id());
    m.put("name", r.name());
    m.put("email", r.email());
    m.put("roleId", r.roleId());
    m.put("roleName", r.roleName());
    m.put("roleCode", r.roleCode());
    m.put("status", r.status());
    m.put("has2fa", r.has2fa());
    boolean expired = r.totpResetAt() != null && !now().isBefore(r.totpResetAt().plus(AdminAuthService.RESET_TTL));
    m.put("resetPending", r.totpResetAt() != null && !expired);
    m.put("resetExpired", expired);
    m.put("lastLoginAt", wall(r.lastLoginAt()));
    m.put("createdAt", wall(r.createdAt()));
    // 角色上的数据范围（第 1 批 D4-a1）：和认证时同一套解析，库里的值认不出按 OWN 显示（和真正生效的一致）
    m.put("dataScope", DataScope.of(r.dataScope()).name());
    TeamRepo.Team t = teams.currentTeamOf(r.id());
    m.put("teamId", t == null ? null : t.id());
    m.put("team", t == null ? "" : t.name());
    return m;
  }

  /** 列表：每行另带能点哪些按钮（宽屏列表行里的"改角色 / 禁用 / 恢复 / 重发邀请"，原型 v6；手机上在详情页点） */
  public List<Map<String, Object>> list(AdminContext ctx) {
    return list(ctx, null);
  }

  /**
   * 员工列表按角色上的数据范围筛（第 1 批 D4-a1）：ALL / TEAM / OWN（大小写不论），不传或空着就是全部；别的值 400 DATA_SCOPE_INVALID
   * （筛选参数是人点出来的，拼错了要说出来，不按 OWN 悄悄筛）。比的是解析后的值，和列表里显示的"数据范围"一致。
   */
  public List<Map<String, Object>> list(AdminContext ctx, String dataScope) {
    return list(ctx, dataScope, null, null, null);
  }

  /**
   * 同上，按创建时间筛（第 6 批 B6-9f，AC-35-06 L11）：默认"全部"，是 LB-2 的例外（Amos 12-22 确认，同通知中心）——
   * span / from / to 都不给 = 不筛；给了按 {@link app.crm.common.web.DayRange#ofAllowingAll}："全部"真不限时间，自定义最长 12 个月。
   * 员工就几十上百人，列表一次全取、在内存里筛（和按数据范围筛一样），返回体不变（还是数组，没有起止）。
   */
  public List<Map<String, Object>> list(AdminContext ctx, String dataScope, String span, String from, String to) {
    DataScope want = dataScopeFilter(dataScope);
    boolean timed = !(span == null || span.isBlank()) || !(from == null || from.isBlank()) || !(to == null || to.isBlank());
    app.crm.common.web.DayRange range = timed ? app.crm.common.web.DayRange.ofAllowingAll(span, from, to, clock) : null;
    LocalDateTime start = range == null ? null : range.startUtc();
    LocalDateTime end = range == null ? null : range.endUtc();
    int activeSa = repo.activeSuperAdmins();
    java.util.Set<Long> star = starRoles();
    return repo.staffList().stream().filter(r -> want == null || want == DataScope.of(r.dataScope()))
        .filter(r -> range == null || (!r.createdAt().isBefore(start) && r.createdAt().isBefore(end))).map(r -> {
      Map<String, Object> m = view(r);
      m.putAll(actions(ctx, r, activeSa, star));
      return m;
    }).toList();
  }

  static DataScope dataScopeFilter(String v) {
    if (v == null || v.isBlank()) return null;
    for (DataScope d : DataScope.values()) if (d.name().equalsIgnoreCase(v.strip())) return d;
    throw new BizException(400, "DATA_SCOPE_INVALID", "数据范围只能是 ALL、TEAM、OWN");
  }

  /**
   * 能点哪些按钮（列表、详情共用；后端执行时再判一次）。重置 2FA：有 XT-09、不是自己、在职、对方是超管时自己也要是超管（S-Q57、AC-14-64）。
   * 禁用、恢复、改角色（第 1 批 D1）：最后一个在职超管不能禁用、不能改成别的角色（R-14-09、AC-14-52）；恢复只给激活过的（NEVER_ACTIVATED）；邀请已作废的什么都不能点。
   * 带 ★ 的角色（Amos 12-10 默认③）：不是超管时不能恢复到它（restoreBlocked = HIGH_RISK_ROLE，按钮灰掉写原因）；谁都不能改自己的角色（不给"改角色"）；
   * 不是超管、对方现在的角色带 ★ 时 fromStarRole = true（改角色弹窗提示改走后只有超管能改回来，不拦）。
   */
  private Map<String, Object> actions(AdminContext ctx, StaffAuthRepo.StaffRow r, int activeSa, java.util.Set<Long> starRoles) {
    long id = r.id();
    boolean saOk = "sa".equals(r.roleCode()) ? ctx.superAdmin() : true;
    boolean lastSa = "sa".equals(r.roleCode()) && "ACTIVE".equals(r.status()) && activeSa <= 1;
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("self", ctx.staffId() == id);
    m.put("canReset2fa", ctx.has(Perms.XT_09) && ctx.staffId() != id && "ACTIVE".equals(r.status()) && saOk);
    m.put("canResendInvite", ctx.has(Perms.XT_01) && "INVITED".equals(r.status()) && saOk);
    m.put("lastSuperAdmin", lastSa);
    // 谁都不能禁用自己（Amos 2026-12-11）：不给按钮，接口另回 403 CANNOT_DISABLE_SELF
    // 已邀请（没激活）的也能禁用（crm-accept-fix#1）
    m.put("canDisable", ctx.has(Perms.XT_01) && ("ACTIVE".equals(r.status()) || "INVITED".equals(r.status())) && saOk && !lastSa && ctx.staffId() != id);
    // 恢复还要角色是启用的（PR #12 运维安全审查 🟢2）；只差角色这一条时给 restoreBlocked，前端把"恢复"按钮灰掉并写原因（PR #13 产品审查 🟡2）
    boolean restorable = ctx.has(Perms.XT_01) && "DISABLED".equals(r.status()) && saOk && repo.everActivated(id);
    boolean roleActive = "ACTIVE".equals(r.roleStatus());
    boolean starOk = ctx.superAdmin() || !starRoles.contains(r.roleId());
    m.put("canRestore", restorable && roleActive && starOk);
    if (restorable && !roleActive) m.put("restoreBlocked", ROLE_DISABLED);
    else if (restorable && !starOk) m.put("restoreBlocked", HIGH_RISK_ROLE);
    // !lastSa 现在是兜底：能改超管行的人自己就是在职超管（saOk），在职超管只剩一个时那一行就是他自己，已被"不能改自己"挡住（PR #14 测试审查 🟢5）；
    // 留着防以后"超管"判定放宽（例如测试管理员、服务器命令也算超管）时漏掉最后一个超管，执行时 changeRole 也会再判
    m.put("canChangeRole", ctx.has(Perms.XT_01) && ("ACTIVE".equals(r.status()) || "INVITED".equals(r.status())) && saOk && !lastSa && ctx.staffId() != id);
    // 不是超管、对方现在的角色带 ★：改角色弹窗里提示"改走后只有超管能改回来"（PR #14 产品审查 🟡3；照样能改走，不拦）
    m.put("fromStarRole", !ctx.superAdmin() && starRoles.contains(r.roleId()));
    return m;
  }

  /** 详情：一行 + 能点哪些按钮；邀请已作废的另给作废原因、时间、谁（首位超管激活时自动作废，🟡2 Amos 12-10 按默认） */
  public Map<String, Object> detail(AdminContext ctx, long id) {
    StaffAuthRepo.StaffRow r = repo.staffRow(id);
    if (r == null) throw new BizException(404, "NOT_FOUND", "没有这个员工");
    Map<String, Object> m = view(r);
    m.putAll(actions(ctx, r, repo.activeSuperAdmins(), starRoles()));
    if (VOIDED.equals(r.status())) {
      StaffAuthRepo.VoidInfo v = repo.voidInfo(id);
      if (v != null) m.put("voided", Map.of("at", wall(v.at()), "by", v.by(), "reason", v.reason() == null ? InviteService.VOID_REASON : v.reason()));
      // 这个邮箱已经用来新建了员工（Amos 12-10 默认②）：按邮箱找现在占着它的那条，详情写"已用于新建员工「名字」（#号）"并链过去（PR #14 产品审查 🟡1）
      StaffAuthRepo.Staff now = repo.byEmail(normEmail(r.email()));
      if (now != null && now.id() != id) m.put("reusedBy", Map.of("id", now.id(), "name", now.name()));
    }
    return m;
  }

  /**
   * 新建员工、改角色时能选的角色：启用的；"超管"只有超管看得到。销售类带 needsTeam = true（新建要选团队，改成它要本人已有团队）。
   * 带 ★ 的角色（highRisk）照样列出，不是超管时 assignable = false，前端选项灰掉（Amos 12-10 默认③）
   */
  public List<Map<String, Object>> assignableRoles(AdminContext ctx) {
    java.util.Set<Long> star = starRoles();
    return repo.roles().stream().filter(r -> "ACTIVE".equals(r.status()) && (ctx.superAdmin() || !"sa".equals(r.code())))
        .map(r -> Map.<String, Object>of("id", r.id(), "name", r.name(), "code", r.code() == null ? "" : r.code(), "highRisk", star.contains(r.id()),
            "assignable", ctx.superAdmin() || !star.contains(r.id()), "needsTeam", needsTeam(r.code())))
        .toList();
  }

  /** ★ 权限点的编号 */
  static final java.util.Set<String> HIGH_RISK_CODES = Perms.ALL.stream().filter(Perms.Perm::highRisk).map(Perms.Perm::code)
      .collect(java.util.stream.Collectors.toUnmodifiableSet());

  /**
   * 带 ★ 的角色号（"超管"角色拥有全部权限点，也算）：只用来显示按钮、选项，执行时 checkRole 另加锁再判。
   * "超管"这一条目前只体现在能选的角色接口的 highRisk（超管看"超管"选项是 true；别的地方 saOk、过滤已经挡住）——StaffRulesTest 固定（PR #14 测试审查 🟢3）
   */
  private java.util.Set<Long> starRoles() {
    java.util.Set<Long> s = new java.util.HashSet<>(repo.rolesWithAny(HIGH_RISK_CODES));
    StaffAuthRepo.RoleRow sa = repo.roleByCode("sa");
    if (sa != null) s.add(sa.id());
    return s;
  }

  /** 恢复时员工的角色带 ★、自己不是超管：canRestore 的 restoreBlocked、接口的 403 HIGH_RISK_ROLE 都用它 */
  static final String HIGH_RISK_ROLE = "HIGH_RISK_ROLE";

  static boolean needsTeam(String roleCode) {
    return "sl".equals(roleCode) || "slm".equals(roleCode);
  }

  /** 原因（{@link Reasons#check}：可以换行）+ 二次确认；返回整理好的原因（\r\n 换成 \n、去掉首尾空白），写审计、发邮件都用它 */
  private static String requireReason(String reason, boolean confirmed) {
    String r = Reasons.check(reason, "原因必填");
    if (!confirmed) throw new BizException(400, "CONFIRM_REQUIRED", "请先勾选二次确认");
    return r;
  }

  /**
   * perms：这个角色的权限点，调用方已按全局锁顺序（角色行 → 角色权限点 → 员工行）在锁员工行之前共享锁读好；
   * 不是超管时必须给（锁顺序机器检查 LockOrderTest 初跑查出：以前在这里、锁住员工行之后才去锁权限点，Amos 2026-12-12 定改代码）
   */
  private void checkRole(AdminContext ctx, StaffAuthRepo.RoleRow role, List<String> perms) {
    if (role == null || !"ACTIVE".equals(role.status())) throw new BizException(400, "ROLE_INVALID", "角色不存在或已停用");
    if ("sa".equals(role.code()) && !ctx.superAdmin()) throw new BizException(403, "SUPER_ADMIN_ONLY", "只有超管能给员工\"超管\"角色");
    // 带 ★ 权限点的角色只有超管能分给员工：新建、改角色、恢复都走这里（Amos 12-10 默认③；以前只拦"超管"角色，PR #12 运维安全审查 🟡1）。
    // role 是调用方已锁住的角色行，perms 是调用方在锁员工行之前共享锁读好的权限点（和编辑角色串行）
    if (!ctx.superAdmin()) {
      if (perms == null) throw new IllegalStateException("checkRole：不是超管时调用方要先按锁顺序读好角色权限点");
      List<String> hi = perms.stream().filter(HIGH_RISK_CODES::contains).toList();
      if (!hi.isEmpty()) {
        throw new BizException(403, HIGH_RISK_ROLE, "角色「" + role.name() + "」带 ★ 权限点（" + String.join("、", hi) + "），只有超管能分给员工",
            Map.<String, Object>of("role", role.name(), "perms", hi));
      }
    }
  }

  static String normEmail(String email) {
    return email == null ? "" : email.strip().toLowerCase(Locale.ROOT);
  }

  /** 新建员工（已邀请）并发邀请邮件；返回员工号（不开事务：下面那个重载自己在事务外看角色、再开事务，规则 15 #5） */
  public long create(AdminContext ctx, String email, String name, long roleId, String reason, boolean confirmed) {
    return create(ctx, email, name, roleId, null, reason, confirmed);
  }

  /** 新建员工；销售类角色要带 teamId（R-14-05），写第一段团队段（不设起点，T-13） */
  public long create(AdminContext ctx, String email, String name, long roleId, Long teamId, String reason, boolean confirmed) {
    String e = email == null ? "" : email.strip();
    if (!EMAIL.matcher(e).matches() || e.length() > 254) throw new BizException(400, "EMAIL_INVALID", "邮箱格式不对");
    String n = name == null ? "" : name.strip();
    if (n.isEmpty() || n.length() > 64) throw new BizException(400, "NAME_INVALID", "姓名必填（最多 64 个字）");
    String why = requireReason(reason, confirmed);
    String lc = normEmail(e);
    // 事务外看一眼角色是不是超管（角色代码建了不改）：事务里第一句就能直接锁在职超管集合，不先普通读角色（规则 15 #5，crm-rule15-legacy-review#1 🔴1）
    StaffAuthRepo.RoleRow peekRole = repo.role(roleId);
    Long saRoleId = peekRole != null && "sa".equals(peekRole.code()) ? peekRole.id() : null;
    Long id = tx.execute(st -> createTx(ctx, e, n, lc, roleId, saRoleId, teamId, why));
    return id;
  }

  private long createTx(AdminContext ctx, String e, String n, String lc, long roleId, Long saRoleId, Long teamId, String reason) {
    // 邮箱全系统唯一（Amos 2026-12-18，员工和客户也不能重复）：事务第一句拿邮箱锁（EmailOwners.claim 只拿锁不读表），
    // 再做完加锁读（在职超管集合 → 角色行 → 角色权限点），之后才查员工、客户两张表占没占用（快照定在邮箱锁之后、所有加锁读之后，规则 15 #5）。
    // 客户用着 → 和员工重复一样回"邮箱已存在"（R-14-05、AC-14-02），在原来判员工重复的地方报（角色不对之类先报，顺序不变）
    owners.claim(lc);
    // 加锁读角色：和"停用角色"串行，停用时数到 0 人之后不会再有人被分到它（PR #12 测试审查 🟡2；停用、改角色也是锁这一行）。
    // 全局锁顺序（见 lockTarget）：新建的是超管时先锁在职超管集合，再锁角色，再插员工
    if (saRoleId != null) repo.lockActiveSuperAdmins(saRoleId);
    StaffAuthRepo.RoleFull rf = repo.roleForUpdate(roleId);
    // 事务外看的"是不是超管"和锁住的对不上（角色代码不改，正常走不到）→ 409 请刷新，不倒过来补锁
    if (rf != null && "sa".equals(rf.code()) != (saRoleId != null)) throw stateChanged();
    StaffAuthRepo.RoleRow role = rf == null ? null : new StaffAuthRepo.RoleRow(rf.id(), rf.code(), rf.name(), rf.status());
    // 角色行 → 角色权限点（共享锁），之后才插员工
    List<String> perms = rf == null || ctx.superAdmin() ? null : repo.rolePermsForShare(roleId);
    // 加锁读都做完了，才普通读（快照从这里定）
    EmailOwners.Owner holder = owners.owner(lc);
    checkRole(ctx, role, perms);
    TeamRepo.Team team = checkTeam(role, teamId);
    if (holder == EmailOwners.Owner.CUSTOMER) throw new BizException(409, "EMAIL_EXISTS", "邮箱已存在");
    StaffAuthRepo.Staff same = repo.byEmail(lc);
    Long replaced = null;
    Long replacedDisabled = null;
    String freed = same == null ? null : releasable(same);
    // 腾是条件更新，没改到（状态刚变）→ 409 请刷新
    if (VOIDED.equals(freed) && !repo.releaseVoidedEmail(same.id())) throw stateChanged();
    if ("DISABLED".equals(freed) && !repo.releaseDisabledEmail(same.id())) throw stateChanged();
    if (VOIDED.equals(freed)) {
      // 查重不算"邀请已作废"的：旧记录保留（腾出邮箱），新建一条新的（Amos 12-10 默认②）。锁顺序：角色行 → 员工行
      replaced = same.id();
    } else if (freed != null) {
      // 也不算"已禁用、从没激活过"的（crm-accept-fix#2，Amos 定方案 A）；激活过又被禁用的照旧算占用
      replacedDisabled = same.id();
    } else if (same != null) {
      throw new BizException(409, "EMAIL_EXISTS", "邮箱已存在");
    }
    long id;
    try {
      id = repo.insertStaff(e, lc, n, role.id(), now());
    } catch (DuplicateKeyException dup) {
      throw new BizException(409, "EMAIL_EXISTS", "邮箱已存在");
    }
    if (team != null) teams.open(id, team.id(), null, ctx.staffId(), now());
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("email", AdminAuthService.maskEmail(lc));
    after.put("name", n);
    after.put("role", role.name());
    if (team != null) after.put("team", team.name());
    after.put("status", "INVITED");
    if (replaced != null) after.put("voidedBefore", replaced);
    if (replacedDisabled != null) after.put("disabledBefore", replacedDisabled);
    audit.write(new Entry(Actor.staff(ctx.staffId(), ctx.name()), AdminAuthService.CATEGORY, "staff", String.valueOf(id), "新建员工", null, after, null, ctx.ip(),
        reason.strip(), true));
    String token = issueInvite(id);
    sendInvite(e, n, token, role.name());
    mail.alert(TemplateKey.STAFF_NEW, MailVars.of().put("operator", ctx.name()).put("staffId", id).put("email", AdminAuthService.maskEmail(lc))
        .put("role", role.name()).put("reason", reason.strip()));
    return id;
  }

  /**
   * 同一邮箱要新建员工时，按邮箱找到的旧记录能不能腾出邮箱（只读，腾由调用方在拿着邮箱锁的方法里做，EmailClaimRuleTest 的调用规则）：
   * 邀请已作废的（Amos 12-10 默认②）→ VOIDED；已禁用且从没激活过的（没用掉过邀请、没绑过 2FA、没登录过；crm-accept-fix#2，Amos 定方案 A）→ DISABLED；
   * 别的（在职、已邀请、激活过又被禁用的）→ null（调用方报邮箱已存在）
   */
  private String releasable(StaffAuthRepo.Staff same) {
    if (VOIDED.equals(same.status())) return VOIDED;
    if ("DISABLED".equals(same.status()) && repo.neverActivated(same.id())) return "DISABLED";
    return null;
  }

  /** 重发邀请（AC-14-54）：只给"已邀请"的；旧链接作废 */
  @Transactional
  public void resend(AdminContext ctx, long id, String reason, boolean confirmed) {
    reason = requireReason(reason, confirmed);
    StaffAuthRepo.Staff s = repo.byIdForUpdate(id);
    if (s == null) throw new BizException(404, "NOT_FOUND", "没有这个员工");
    if (VOIDED.equals(s.status())) throw voided();
    if (!"INVITED".equals(s.status())) throw new BizException(409, "NOT_INVITED", "这位员工已经激活，不用重发邀请");
    if ("sa".equals(s.roleCode()) && !ctx.superAdmin()) throw new BizException(403, "SUPER_ADMIN_ONLY", "只有超管能给员工\"超管\"角色");
    int revoked = repo.revokeInvites(id, now());
    String token = issueInvite(id);
    audit.write(new Entry(Actor.staff(ctx.staffId(), ctx.name()), AdminAuthService.CATEGORY, "staff", String.valueOf(id), "重发邀请", null,
        Map.of("oldLinksRevoked", revoked), null, ctx.ip(), reason.strip(), true));
    sendInvite(s.email(), s.name(), token, repo.staffRow(id).roleName());
  }

  /**
   * 恢复（R-14-10：已禁用 → 在职；接口 POST /api/admin/staff/{id}/restore，要 XT-01，第 1 批 D1）。只许走这里，不要另写 SQL
   * （StaffPageTest 的静态检查盯着：生产代码里把员工改成 ACTIVE 的只许 activate、restore 两处）。"邀请已作废"的不能恢复（Amos 12-10 按默认）。
   * 从没激活过的员工（没用掉过邀请链接，也就是没设好密码、没绑好 2FA；例如首位超管激活后被作废的其余"已邀请"超管）不能恢复：
   * 只看 status 会把从没设过密码、没绑过 2FA 的行恢复成在职（PR #11 产品复审 🟡2③）。要用就重新邀请。
   * TODO(产品定)：恢复后原密码和 2FA 照旧可用：因"疑似被盗号"禁用的人恢复时会把盗号者放回来——"恢复时强制重置 2FA 或密码"的选项交产品定
   *（PR #11 运维安全终审 🟢5；第 1 批 D1 照旧不做，见项目索引问题索引）。
   */
  public void restore(AdminContext ctx, long id, String reason, boolean confirmed) {
    String why = requireReason(reason, confirmed);
    Peek p = peek(id);
    tx.executeWithoutResult(st -> restoreTx(ctx, id, why, p));
  }

  private void restoreTx(AdminContext ctx, long id, String reason, Peek p) {
    // 不是超管时要判角色带不带 ★：权限点在锁员工行之前锁（角色行 → 角色权限点 → 员工行）
    Locked l = lockTarget(p, !ctx.superAdmin());
    StaffAuthRepo.Staff s = l.s();
    if (s == null) throw new BizException(404, "NOT_FOUND", "没有这个员工");
    if (VOIDED.equals(s.status())) throw voided();
    if (!"DISABLED".equals(s.status())) throw new BizException(409, "NOT_DISABLED", "这位员工没有被禁用，不用恢复");
    if ("sa".equals(s.roleCode()) && !ctx.superAdmin()) throw new BizException(403, "SUPER_ADMIN_ONLY", "只有超管能给员工\"超管\"角色");
    // 恢复也要看角色：角色在他被禁用期间停用了，不能带着停用角色的权限回到在职（PR #12 运维安全审查 🟢2；permsOf 也按角色状态过滤，第二道）
    StaffAuthRepo.RoleRow role = l.role(s.roleId());
    if (role != null && !"ACTIVE".equals(role.status())) throw restoreRoleDisabled(role.name());
    checkRole(ctx, role, l.perms());
    if (!repo.everActivated(id)) {
      throw new BizException(409, "NEVER_ACTIVATED", "这位员工从没激活过（没设好密码、没绑好 2FA），不能恢复；要用请重新邀请");
    }
    // SQL 自己再核一遍"禁用 + 用掉过邀请"。上面已锁住这一行，正常走不到这里；走到了说明状态刚被别处改过，
    // 和"从没激活过"分开报，提示刷新重试（PR #11 测试复审 🟢3）
    if (!repo.restore(id)) throw new BizException(409, "STATE_CHANGED", "这位员工刚被别人改过，请刷新后再试");
    audit.write(new Entry(Actor.staff(ctx.staffId(), ctx.name()), AdminAuthService.CATEGORY, "staff", String.valueOf(id), "恢复", Map.of("status", "DISABLED"),
        Map.of("status", "ACTIVE"), null, ctx.ip(), reason.strip(), true));
  }

  /** 恢复时员工的角色已停用：canRestore 的 restoreBlocked、恢复接口的 ROLE_INVALID 都用它（前端按 reason 取专门的提示） */
  static final String ROLE_DISABLED = "ROLE_DISABLED";

  /**
   * 恢复被拒：角色已停用（PR #13 产品审查 🟡2）。还是 400 ROLE_INVALID，带 reason = ROLE_DISABLED 和角色名，提示"先到角色页重新启用它，再来恢复"；
   * 不提"换个角色"：已禁用的员工不能改角色（要先恢复）。
   */
  private static BizException restoreRoleDisabled(String roleName) {
    return new BizException(400, "ROLE_INVALID", "这位员工的角色「" + roleName + "」已停用，请先到「角色」页重新启用它，再来恢复",
        Map.<String, Object>of("reason", ROLE_DISABLED, "role", roleName));
  }

  /** "邀请已作废"（首位超管激活时其余已邀请的超管被自动作废）：单独一个状态，不算已禁用，不能恢复、不能重发（Amos 12-10 按默认） */
  static final String VOIDED = "VOIDED";

  private static BizException voided() {
    return new BizException(409, "INVITE_VOIDED", "这位员工的邀请已作废（首位超管激活时自动作废），不能恢复、不能重发；要用请用同一邮箱新建员工");
  }

  /**
   * 禁用（R-14-09，第 1 批 D1；XT-01 ★：原因必填、二次确认、高危审计）：在职 → 已禁用，这个人的会话全部失效。
   * 最后一个在职超管不能禁用（AC-14-52，锁住全部在职超管再数，两个超管同时互相禁用也不会一个都不剩）；超管行只有超管能禁用。
   * 谁都不能禁用自己，超管也不行（Amos 2026-12-11）：403 CANNOT_DISABLE_SELF，在加锁、改任何东西之前就拒（会话、审批单、审计、邮件都不动）。
   * TODO(第 2 批)：名下有客户、是 IB 对接销售或有未完成跟进的销售 → 拒绝"请先离职交接"（R-12-11、AC-14-53，客户第 2 批才有）。
   * 手上已领取的审批单同一事务释放回待领取（R-14-09、说明书 16.7；第 1 批 D2）：锁顺序 员工行 → 会话行 → 审批单，和领取、审批的"员工行 → 审批单"同向。
   */
  public void disable(AdminContext ctx, long id, String reason, boolean confirmed) {
    String why = requireReason(reason, confirmed);
    if (ctx.staffId() == id) throw new BizException(403, CANNOT_DISABLE_SELF, "不能禁用自己，请另一位有权限的人来操作");
    Peek p = peek(id);
    tx.executeWithoutResult(st -> disableTx(ctx, id, why, p));
  }

  private void disableTx(AdminContext ctx, long id, String why, Peek p) {
    Locked l = lockTarget(p, false);
    StaffAuthRepo.Staff s = l.s();
    if (s == null) throw new BizException(404, "NOT_FOUND", "没有这个员工");
    if (VOIDED.equals(s.status())) throw voided();
    String from = s.status();
    // 已邀请（还没激活）的也能禁用（crm-accept-fix#1，整体验收 🟡2：以前只有在职的能禁用，发错、不要了的邀请链接停不掉）
    if (!"ACTIVE".equals(from) && !"INVITED".equals(from)) throw new BizException(409, "NOT_ACTIVE", "只有在职或已邀请的员工能禁用");
    if ("sa".equals(s.roleCode())) {
      if (!ctx.superAdmin()) throw new BizException(403, "SUPER_ADMIN_ONLY", "只有超管能禁用超管");
      // 已邀请的超管不在"在职超管"里，禁用他不会少在职超管
      if ("ACTIVE".equals(from) && l.activeSa().size() <= 1) throw lastSuperAdmin();
    }
    if (!repo.disable(id, from)) throw stateChanged();
    LocalDateTime now = now();
    int sessions = repo.revokeAll(id, now);
    // 没用掉的邀请链接同一事务作废：禁用后打开链接、设密码、绑 2FA 都回 INVITE_INVALID。和"接受邀请"都先锁这一行员工，
    // 谁先锁上谁先做：禁用在前，接受邀请锁上后看到已禁用被拒；接受在前，禁用看到的是在职，照在职禁用（不会"禁用了却激活了"）
    int invitesRevoked = repo.revokeInvites(id, now);
    int released = approvals.releaseClaimsOf(id, perm -> false, Actor.staff(ctx.staffId(), ctx.name()), ctx.ip(), ApprovalCenter.WHY_STAFF_DISABLED);
    audit.write(new Entry(Actor.staff(ctx.staffId(), ctx.name()), AdminAuthService.CATEGORY, "staff", String.valueOf(id), "禁用", Map.of("status", from),
        Map.of("status", "DISABLED", "sessionsRevoked", sessions, "invitesRevoked", invitesRevoked, "approvalsReleased", released), null, ctx.ip(), why, true));
  }

  /** 禁用自己被拒（Amos 2026-12-11） */
  static final String CANNOT_DISABLE_SELF = "CANNOT_DISABLE_SELF";

  /**
   * 加锁的目标员工；目标是超管时 activeSa 是先锁住的全部在职超管（否则 null）；roles 是按顺序锁住的角色行；
   * perms 是要读权限点时（withPerms）在锁员工行之前共享锁读到的角色权限点（要改成的角色，没有就是他现在的角色；角色不存在时为空列表），不读时为 null
   */
  private record Locked(StaffAuthRepo.Staff s, List<Long> activeSa, Map<Long, StaffAuthRepo.RoleFull> roles, List<String> perms) {
    StaffAuthRepo.RoleRow role(long roleId) {
      StaffAuthRepo.RoleFull r = roles.get(roleId);
      return r == null ? null : new StaffAuthRepo.RoleRow(r.id(), r.code(), r.name(), r.status());
    }
  }

  /**
   * 锁目标员工。全局锁顺序（所有写员工、角色的路径都照这个顺序，PR #12 测试审查 🟡1、运维安全审查 🟡2）：
   * ① 在职超管集合（目标是超管时，{@code lockActiveSuperAdmins}，按员工号）→ ② 角色行（目标现在的角色 + 要改成的角色，按角色号从小到大）→ ③ 角色权限点（要判 ★ / 能不能审时，共享锁）→ ④ 员工行。
   * 编辑 / 停用角色是"角色 → 这个角色下的员工"，新建员工是"角色 → 插员工"，都和这里同向，所以不会互相等成一个圈。
   * 以前反着：先锁目标再锁超管（两个超管互相禁用死锁），锁员工时 JOIN 顺带锁了他的角色行（编辑角色、两人互换角色死锁）。
   * 先不加锁看一眼目标是谁、在哪个角色（{@link #peek}，在事务外）；锁上后角色变了或变成了超管（刚被别人改过）→ 409 请刷新，不倒过来补锁。
   */
  private Locked lockTarget(Peek p, boolean withPerms) {
    StaffAuthRepo.StaffRow peek = p.target();
    long id = p.id();
    long[] alsoRoles = p.alsoRoles();
    if (peek == null) return new Locked(null, null, Map.of(), null);
    // 目标是超管，或要把他改成超管（会插进"超管"那一段索引，lockActiveSuperAdmins 锁着那一段）→ 先锁在职超管集合
    List<Long> sas = p.saRoleId() != null ? repo.lockActiveSuperAdmins(p.saRoleId()) : null;
    java.util.TreeSet<Long> roleIds = new java.util.TreeSet<>();
    roleIds.add(peek.roleId());
    for (long r : alsoRoles) roleIds.add(r);
    Map<Long, StaffAuthRepo.RoleFull> roles = new java.util.HashMap<>();
    for (long r : roleIds) {
      StaffAuthRepo.RoleFull rf = repo.roleForUpdate(r);
      if (rf != null) roles.put(r, rf);
    }
    // ③ 角色权限点（共享锁）：在员工行之前，和审批人 ApprovalAdminService、编辑角色同向（锁顺序机器检查初跑查出，Amos 2026-12-12 定）
    long permRole = alsoRoles.length > 0 ? alsoRoles[0] : peek.roleId();
    List<String> perms = !withPerms ? null : roles.containsKey(permRole) ? repo.rolePermsForShare(permRole) : List.of();
    StaffAuthRepo.Staff s = repo.byIdForUpdate(id);
    if (s == null || s.roleId() != peek.roleId() || ("sa".equals(s.roleCode()) && sas == null)) throw stateChanged();
    return new Locked(s, sas, roles, perms);
  }

  /**
   * 事务外看一眼的目标员工（没有 → target 为 null）和要改成的角色是不是超管（LockOrder 规则 15 #4，"RR 快照早于加锁"：
   * 以前在事务里先普通读员工行、角色行，快照定在加锁之前，锁上后再读的团队段、员工行都是加锁前的旧快照）。
   * 只用来决定先锁哪些行；锁上后 {@link #lockTarget} 按锁住的员工行核对，对不上 409
   */
  record Peek(long id, StaffAuthRepo.StaffRow target, Long saRoleId, long[] alsoRoles) {}

  /** saRoleId：目标是超管、或要把他改成超管时是"超管"角色号（要先锁在职超管集合），否则 null */
  private Peek peek(long id, long... alsoRoles) {
    StaffAuthRepo.StaffRow target = repo.staffRow(id);
    Long saRoleId = target != null && "sa".equals(target.roleCode()) ? Long.valueOf(target.roleId()) : null;
    for (long r : alsoRoles) {
      StaffAuthRepo.RoleRow rr = repo.role(r);
      if (rr != null && "sa".equals(rr.code())) saRoleId = rr.id();
    }
    return new Peek(id, target, saRoleId, alsoRoles);
  }

  private static BizException stateChanged() {
    return new BizException(409, "STATE_CHANGED", "这位员工刚被别人改过，请刷新后再试");
  }

  private static BizException lastSuperAdmin() {
    return new BizException(409, "LAST_SUPER_ADMIN", "这是最后一个在职的超管，不能禁用、不能改成别的角色");
  }

  /**
   * 改员工的角色（R-14-08，第 1 批 D1；XT-01 ★）：一个员工一个角色；只能选启用的角色；"超管"只有超管能给，超管行只有超管能改；
   * 最后一个在职超管不能改成别的角色。权限版本 +1：对方下一次请求就按新权限，并提示"权限已变更"。改前改后进审计（R-14-04）。
   * 手上已领取、新角色不能审的审批单同一事务释放（R-14-08；第 1 批 D2）：新角色的权限点在已锁住的角色行下、锁员工行之前共享锁读，锁顺序 角色行 → 角色权限点 → 员工行 → 审批单。
   */
  public void changeRole(AdminContext ctx, long id, long roleId, String reason, boolean confirmed) {
    String why = requireReason(reason, confirmed);
    // 谁都不能改自己的角色，超管也不行（Amos 12-10 默认③）
    if (ctx.staffId() == id) throw new BizException(403, "CANNOT_CHANGE_OWN_ROLE", "不能改自己的角色，请另一位有权限的人来改");
    Peek p = peek(id, roleId);
    tx.executeWithoutResult(st -> changeRoleTx(ctx, id, roleId, why, p));
  }

  private void changeRoleTx(AdminContext ctx, long id, long roleId, String reason, Peek p) {
    // 新角色的权限点（判 ★、判还能不能审手上的单）在锁员工行之前锁：角色行 → 角色权限点 → 员工行
    Locked l = lockTarget(p, true);
    StaffAuthRepo.Staff s = l.s();
    if (s == null) throw new BizException(404, "NOT_FOUND", "没有这个员工");
    if (VOIDED.equals(s.status())) throw voided();
    if (!"ACTIVE".equals(s.status()) && !"INVITED".equals(s.status())) throw new BizException(409, "NOT_ACTIVE", "已禁用的员工不能改角色，先恢复");
    if ("sa".equals(s.roleCode()) && !ctx.superAdmin()) throw new BizException(403, "SUPER_ADMIN_ONLY", "只有超管能改超管的角色");
    StaffAuthRepo.RoleRow role = l.role(roleId);
    checkRole(ctx, role, l.perms());
    // 原来的角色：锁住的员工行上的角色号、锁住的角色行上的名字（不再普通读员工行，规则 15 #4）
    if (s.roleId() == roleId) throw new BizException(400, "SAME_ROLE", "角色没有变");
    StaffAuthRepo.RoleRow from = l.role(s.roleId());
    String fromName = from == null ? "" : from.name();
    if ("sa".equals(s.roleCode()) && "ACTIVE".equals(s.status()) && l.activeSa().size() <= 1) throw lastSuperAdmin();
    // 手上的审批单在任何普通读之前锁（员工行 → 审批单，规则 15 #4：以前先普通读员工行、团队段，快照定在锁审批单之前）；下面拒绝时整个事务回滚
    int released = approvals.releaseClaimsOf(id, ApprovalAdminService.canReview("sa".equals(role.code()), l.perms()),
        Actor.staff(ctx.staffId(), ctx.name()), ctx.ip(), ApprovalCenter.WHY_PERM_CHANGED);
    // 改成销售类要本人已有团队（R-14-05）：员工行已锁，团队段只在锁员工行之后改，这里读到的就是准的
    if (needsTeam(role.code()) && teams.currentTeam(id) == null) throw teamRequired();
    repo.setRole(id, roleId);
    audit.write(new Entry(Actor.staff(ctx.staffId(), ctx.name()), AdminAuthService.CATEGORY, "staff", String.valueOf(id), "改角色",
        Map.of("role", fromName), Map.of("role", role.name(), "approvalsReleased", released), null, ctx.ip(), reason.strip(), true));
    mail.alert(TemplateKey.STAFF_ROLE, MailVars.of().put("operator", ctx.name()).put("staffId", id).put("fromRole", fromName).put("toRole", role.name())
        .put("reason", reason.strip()));
  }

  private static BizException teamRequired() {
    return new BizException(400, "TEAM_REQUIRED", "销售、销售主管要选团队");
  }

  /** 新建时的团队：销售类必须给；给了就要存在、启用（团队不加锁：本批团队只增不停用） */
  private TeamRepo.Team checkTeam(StaffAuthRepo.RoleRow role, Long teamId) {
    if (teamId == null) {
      if (needsTeam(role.code())) throw teamRequired();
      return null;
    }
    TeamRepo.Team t = teams.byId(teamId);
    if (t == null || !"ACTIVE".equals(t.status())) throw new BizException(400, "TEAM_NOT_FOUND", "团队不存在");
    return t;
  }

  /**
   * 设 / 换员工的团队（XT-01 ★：原因必填、二次确认、高危审计）。锁顺序同改角色：角色行 → 员工行，之后才改团队段。
   * 还没有团队 → 写第一段（不设起点，T-13）；已有 → 按生效时刻函数（{@code forReview}，夏令时结束那一小时 409）关旧段、开新段，同一个时刻（R-12-12：
   * 换团队前的业绩留在原团队）。数据范围"本团队"下一次请求就按新的。
   */
  public void setTeam(AdminContext ctx, long id, Long teamId, String reason, boolean confirmed) {
    String why = requireReason(reason, confirmed);
    if (teamId == null) throw new BizException(400, "TEAM_REQUIRED", "请选团队");
    Peek p = peek(id);
    tx.executeWithoutResult(st -> setTeamTx(ctx, id, teamId, why, p));
  }

  private void setTeamTx(AdminContext ctx, long id, long teamId, String reason, Peek p) {
    Locked l = lockTarget(p, false);
    StaffAuthRepo.Staff s = l.s();
    if (s == null) throw new BizException(404, "NOT_FOUND", "没有这个员工");
    if (VOIDED.equals(s.status())) throw voided();
    if (!"ACTIVE".equals(s.status()) && !"INVITED".equals(s.status())) throw new BizException(409, "NOT_ACTIVE", "已禁用的员工不能换团队，先恢复");
    if ("sa".equals(s.roleCode()) && !ctx.superAdmin()) throw new BizException(403, "SUPER_ADMIN_ONLY", "只有超管能改超管");
    TeamRepo.Team t = teams.byId(teamId);
    if (t == null || !"ACTIVE".equals(t.status())) throw new BizException(400, "TEAM_NOT_FOUND", "团队不存在");
    Long cur = teams.currentTeam(id);
    if (cur != null && cur == teamId) throw new BizException(400, "SAME_TEAM", "团队没有变");
    String from = cur == null ? null : teams.byId(cur).name();
    LocalDateTime at = null;
    if (cur != null) {
      at = effective.forReview().mt5Utc();
      if (teams.closeOpen(id, at) != 1) throw stateChanged();
    }
    teams.open(id, teamId, at, ctx.staffId(), now());
    Map<String, Object> before = new LinkedHashMap<>();
    before.put("team", from == null ? "" : from);
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("team", t.name());
    after.put("effectiveFrom", at == null ? "" : wall(at));
    audit.write(new Entry(Actor.staff(ctx.staffId(), ctx.name()), AdminAuthService.CATEGORY, "staff", String.valueOf(id), "设团队", before, after, null, ctx.ip(),
        reason.strip(), true));
  }

  /** 发一张新的邀请（72 小时），返回令牌原值（只在这里出现一次） */
  String issueInvite(long staffId) {
    String t = Tokens.newToken();
    LocalDateTime now = now();
    repo.insertInvite(Tokens.sha256(t), staffId, now, now.plus(INVITE_TTL));
    return t;
  }

  /** 邀请链接：令牌放在 # 后面（浏览器不发给服务器，不进 Nginx 访问日志） */
  String inviteLink(String token) {
    return (publicUrl.isEmpty() ? "" : publicUrl) + "/invite#" + token;
  }

  private void sendInvite(String to, String name, String token, String roleName) {
    mail.send(TemplateKey.STAFF_INVITE, to, MailVars.of().put("name", name).put("role", roleName).put("deadline", wall(now().plus(INVITE_TTL)))
        .put("link", inviteLink(token)));
  }


  /**
   * 首位超管（服务器命令 {@code crm admin-init}，开发计划 07 第 1 节"后台初始密码、超管 TOTP 只在服务器上由 Amos 执行"）：
   * 已经有在职超管就拒绝（以后由超管在后台邀请）；同一个邮箱已经是"已邀请"的超管 → 作废旧链接、发新链接；邮箱被别的员工占了 → 拒绝。
   * 链接只返回给服务器命令打印在 Amos 的终端上，不发邮件（测试服的信都进假邮箱）。
   */
  @Transactional
  public Map<String, Object> bootstrap(String email, String name, String operator, Map<String, String> identity) {
    Reset2faService.checkOperator(operator);
    String e = email == null ? "" : email.strip();
    if (!EMAIL.matcher(e).matches() || e.length() > 254) throw new BizException(400, "EMAIL_INVALID", "--email 格式不对");
    String n = name == null ? "" : name.strip();
    if (Reset2faService.blank(n) || n.length() > 64) throw new BizException(400, "NAME_INVALID", "--name 必填（最多 64 个字）");
    // 员工名会显示在后台、写进审计和邀请：和经办人同一套字符检查（PR #15 测试审查 🟡3）
    Reset2faService.checkChars("NAME_BAD_CHAR", "--name", n);
    String lc = normEmail(e);
    // 邮箱全系统唯一（Amos 2026-12-18）：和后台新建员工一样，事务第一条语句拿邮箱锁；客户用着 → "邮箱已存在"（R-14-05 原文），在原来判邮箱的地方报。
    // 这里锁后没有加锁读，拿完锁直接查占用
    owners.claim(lc);
    EmailOwners.Owner holder = owners.owner(lc);
    StaffAuthRepo.RoleRow sa = repo.roleByCode("sa");
    int activeSa = repo.activeSuperAdmins();
    // 在职的只有压测账号（压测造数建的 @loadtest.invalid 超管，压测收尾时停用；收尾没跑完才会还在职，crm-prod-loadtest-flow#1）：单独说，
    // 免得服务器命令把它当成"链接被别人用掉"
    if (activeSa > 0 && activeSa == repo.activeLoadtestSuperAdmins()) {
      throw new BizException(409, "LOADTEST_ADMIN_ACTIVE", "在职超管只有压测账号（@" + StaffAuthRepo.LOADTEST_DOMAIN + "，压测没收尾）：先执行 sudo crm loadtest finish --operator <姓名> 停用它，再建首位超管");
    }
    if (activeSa > 0) throw new BizException(409, "SUPER_ADMIN_EXISTS", "已经有在职超管：新员工请超管在后台员工页邀请");
    if (holder == EmailOwners.Owner.CUSTOMER) throw new BizException(409, "EMAIL_EXISTS", "邮箱已存在");
    StaffAuthRepo.Staff existing = repo.byEmail(lc);
    // 邀请已作废的旧记录不算占用：腾出邮箱、旧记录保留，下面新建一条（Amos 12-10 默认②，和后台新建员工一样）
    // 已禁用、从没激活过的同样腾出（crm-accept-fix#2，和后台新建员工一样）
    Long replaced = null;
    Long replacedDisabled = null;
    String freed = existing == null ? null : releasable(existing);
    if (VOIDED.equals(freed) && !repo.releaseVoidedEmail(existing.id())) throw stateChanged();
    if ("DISABLED".equals(freed) && !repo.releaseDisabledEmail(existing.id())) throw stateChanged();
    if (freed != null) {
      if (VOIDED.equals(freed)) replaced = existing.id();
      else replacedDisabled = existing.id();
      existing = null;
    }
    if (existing != null && (!"sa".equals(existing.roleCode()) || !"INVITED".equals(existing.status()))) {
      throw new BizException(409, "EMAIL_EXISTS", "这个邮箱已经是别的员工在用");
    }
    // 链接等于超管账号的开通凭据：每次执行先作废所有"已邀请、没激活"超管的旧链接（不论邮箱是不是同一个），
    // 漏出去的链接在激活前重跑一次 admin-init 就作废（PR #10 运维安全复审 🟡N1）
    int revoked = repo.revokeInvitedSuperAdminInvites(sa.id(), now());
    long id;
    String action;
    if (existing != null) {
      id = existing.id();
      action = "首位超管·重发邀请";
    } else {
      try {
        id = repo.insertStaff(e, lc, n, sa.id(), now());
      } catch (DuplicateKeyException dup) {
        // 同时有另一个请求刚用这个邮箱建了员工（这里没加锁）：和后台新建员工一样回 409，不冒 500（PR #14 测试审查 🟢1）
        throw new BizException(409, "EMAIL_EXISTS", "这个邮箱已经是别的员工在用");
      }
      action = "首位超管·新建";
    }
    String actorName = Reset2faService.serverActorName(identity, operator);
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("email", AdminAuthService.maskEmail(lc));
    after.put("name", existing != null ? existing.name() : n);
    after.put("role", sa.name());
    after.put("status", "INVITED");
    after.put("revokedOldLinks", revoked);
    // 和后台新建员工一样记下腾走了哪条作废记录的邮箱（PR #14 运维安全审查 🟢2）
    if (replaced != null) after.put("voidedBefore", replaced);
    if (replacedDisabled != null) after.put("disabledBefore", replacedDisabled);
    audit.write(new Entry(new Actor(Audit.ActorType.SERVER_CMD, null, actorName), AdminAuthService.CATEGORY, "staff", String.valueOf(id), action, null, after,
        identity.isEmpty() ? null : identity, null, null, true));
    String token = issueInvite(id);
    mail.alert(TemplateKey.STAFF_NEW_INIT, MailVars.of().put("operator", actorName).put("staffId", id).put("email", AdminAuthService.maskEmail(lc)));
    return Map.of("staffId", id, "link", inviteLink(token), "expiresAt", wall(now().plus(INVITE_TTL)));
  }

  /** 演示管理员的邮箱（crm-demo-env#1）：演示数据都在 demo.example.test 下，一眼看得出不是真人 */
  public static final String DEMO_ADMIN_EMAIL = "demo-admin@demo.example.test";
  static final String DEMO_ADMIN_NAME = "演示管理员";

  /**
   * 演示管理员（crm-demo-env#1，服务器命令 {@code crm demo-seed}，只在测试环境）：给灌演示数据的模拟器一个"已邀请"的超管，返回邀请令牌原值
   * （只交给容器里的服务器命令，由它转给 mt5-sim 里的灌数程序当场激活；不发邮件、不打印链接）。
   * 已经激活过：不带 resume → 409 DEMO_ADMIN_ACTIVE（灌过或灌到一半，要接着灌就加 --resume）；带 resume（crm-demo-env#3，接着灌）→
   * 下线它的全部会话、作废旧链接、回到"已邀请"并清掉密码和 2FA，发新链接，灌数程序照新链接重新设随机密码、绑 2FA（原来的密码谁也没见过）。
   * 还是"已邀请" → 作废它以前的链接、发新的；被停用 / 作废了 → 409 DEMO_ADMIN_STATE；邮箱被客户或别的员工占了 → 409。
   * 生产配置下这个方法所在的接口根本不注册（{@code DemoOpsController} 带非生产 profile，ProductionGuard 还会因为它拒绝启动），这里不再判。
   */
  @Transactional
  public Map<String, Object> demoAdmin(String operator, Map<String, String> identity, boolean resume) {
    Reset2faService.checkOperator(operator);
    String lc = normEmail(DEMO_ADMIN_EMAIL);
    owners.claim(lc);
    if (owners.owner(lc) == EmailOwners.Owner.CUSTOMER) throw new BizException(409, "EMAIL_EXISTS", "演示管理员的邮箱被客户占了");
    StaffAuthRepo.RoleRow sa = repo.roleByCode("sa");
    StaffAuthRepo.Staff existing = repo.byEmail(lc);
    if (existing != null && !"sa".equals(existing.roleCode())) throw new BizException(409, "EMAIL_EXISTS", "演示管理员的邮箱被别的员工占了");
    if (existing != null && "ACTIVE".equals(existing.status()) && !resume) {
      throw new BizException(409, "DEMO_ADMIN_ACTIVE", "演示数据已经灌过或灌到一半（演示管理员已激活）；要接着灌、重新拿全部演示账号的密码，加 --resume 再执行");
    }
    if (existing != null && !"ACTIVE".equals(existing.status()) && !"INVITED".equals(existing.status())) {
      throw new BizException(409, "DEMO_ADMIN_STATE", "演示管理员被停用或作废了，不能接着灌；要从头来就重建整套（项目地图「灌演示数据」）");
    }
    long id;
    String action;
    Map<String, Object> before = null;
    if (existing != null && "ACTIVE".equals(existing.status())) {
      id = existing.id();
      LocalDateTime now = now();
      int sessions = repo.revokeAll(id, now);
      repo.revokeInvites(id, now);
      if (!repo.resetDemoAdminToInvited(id, lc)) throw stateChanged();
      action = "演示管理员·重置（接着灌）";
      before = Map.of("status", "ACTIVE", "sessionsRevoked", sessions);
    } else if (existing != null) {
      id = existing.id();
      repo.revokeInvites(id, now());
      action = "演示管理员·重发邀请";
    } else {
      try {
        id = repo.insertStaff(DEMO_ADMIN_EMAIL, lc, DEMO_ADMIN_NAME, sa.id(), now());
      } catch (DuplicateKeyException dup) {
        throw new BizException(409, "EMAIL_EXISTS", "演示管理员的邮箱被别的员工占了");
      }
      action = "演示管理员·新建";
    }
    String actorName = Reset2faService.serverActorName(identity, operator);
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("email", AdminAuthService.maskEmail(lc));
    after.put("name", DEMO_ADMIN_NAME);
    after.put("role", sa.name());
    after.put("status", "INVITED");
    audit.write(new Entry(new Actor(Audit.ActorType.SERVER_CMD, null, actorName), AdminAuthService.CATEGORY, "staff", String.valueOf(id), action, before, after,
        identity.isEmpty() ? null : identity, null, null, true));
    return Map.of("staffId", id, "email", DEMO_ADMIN_EMAIL, "token", issueInvite(id), "resumed", before != null);
  }
}
