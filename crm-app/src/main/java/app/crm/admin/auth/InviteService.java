package app.crm.admin.auth;

import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 接受邀请（说明书 R-14-06、AC-14-54、AC-14-55；14.7"邀请链接被点了两次"）：打开链接 → 设密码 → 扫码绑 2FA → 输码，**绑好才变"在职"**。
 * 只设了密码、没绑 2FA 的仍是"已邀请"：密码登录被拒（NOT_ACTIVE），也拿不到会话，调任何后台接口都是 401。
 * 这几个接口不要会话，但和登录一样先查 IP 白名单、按 IP 限次（同一组计数）。
 */
@Service
public class InviteService {
  /** "首位超管激活时自动作废其余邀请"那条审计的动作名、原因（员工详情据此显示"邀请已作废"的原因、时间、经办人） */
  static final String VOID_ACTION = "首位超管·作废其余邀请";
  static final String VOID_REASON = "首位超管激活时自动作废";

  private final StaffAuthRepo repo;
  private final AdminAuthService auth;
  private final TotpCipher cipher;
  private final Audit audit;
  private final Clock clock;
  /**
   * 三个入口的事务（LockOrder 规则 15 #10，"RR 快照早于加锁"）：IP 白名单、限次、"看一眼邀请"都在事务外；事务第一句就是加锁，
   * 锁上后再按最新数据核对邀请（以前在事务里先读白名单、邀请，快照定在加锁之前：锁员工行时等着的重发邀请刚作废的旧链接，锁上后照样能设密码）
   */
  private final TransactionTemplate tx;

  InviteService(StaffAuthRepo repo, AdminAuthService auth, TotpCipher cipher, Audit audit, Clock clock, PlatformTransactionManager txm) {
    this.tx = new TransactionTemplate(txm);
    this.repo = repo;
    this.auth = auth;
    this.cipher = cipher;
    this.audit = audit;
    this.clock = clock;
  }

  /** 打开链接时看一眼：给前端显示谁的邀请（邮箱打码）、到哪一步了 */
  public record Info(String maskedEmail, String name, boolean passwordSet) {}

  private LocalDateTime now() {
    return ClockConfig.utc(clock);
  }

  private void gate(String ip) {
    auth.limitLogin(ip);
    if (!auth.ipAllowed(ip)) {
      throw new BizException(403, "IP_DENIED", "登录被拒：你的 IP " + ip + " 不在白名单。请联系管理员。已记日志。", Map.<String, Object>of("ip", ip));
    }
  }

  /** 不加锁看一眼邀请：没有、作废 → 无效；用过 → 已激活；过期 → 过期 */
  private StaffAuthRepo.Invite usable(String token) {
    StaffAuthRepo.Invite inv = token == null || token.isBlank() ? null : repo.invite(Tokens.sha256(token.strip()));
    if (inv == null || inv.revokedAt() != null) throw new BizException(404, "INVITE_INVALID", "邀请链接无效（可能已经重发过），请用最新一封邀请邮件里的链接");
    if (inv.usedAt() != null) throw new BizException(409, "INVITE_USED", "已激活，请登录");
    if (!inv.expiresAt().isAfter(now())) throw new BizException(410, "INVITE_EXPIRED", "邀请已过期，请联系超管重发");
    return inv;
  }

  /**
   * 事务里：先加锁读员工（员工号来自事务外看的那一眼），锁上后再核对一遍邀请（这时读到的是锁住之后的数据）：邀请不能用照上面报；
   * 员工不是"已邀请" → 已激活
   */
  private StaffAuthRepo.Staff valid(String token, long staffId) {
    StaffAuthRepo.Staff s = repo.byIdForUpdate(staffId);
    // 先看员工状态（和以前一样：等锁期间被首位超管作废、被激活的，照旧回"已激活"），再核对邀请
    // 等锁期间被禁用（crm-accept-fix#1）：链接已随禁用作废，照无效链接报，不说"已激活"
    if (s != null && "DISABLED".equals(s.status())) usable(token);
    if (s == null || !"INVITED".equals(s.status())) throw new BizException(409, "INVITE_USED", "已激活，请登录");
    if (usable(token).staffId() != staffId) throw new BizException(404, "INVITE_INVALID", "邀请链接无效（可能已经重发过），请用最新一封邀请邮件里的链接");
    return s;
  }

  public Info check(String token, String ip) {
    gate(ip);
    long staffId = usable(token).staffId();
    return tx.execute(st -> {
      StaffAuthRepo.Staff s = valid(token, staffId);
      return new Info(AdminAuthService.maskEmail(s.emailLc()), s.name(), s.passwordHash() != null);
    });
  }

  /** 设密码（S-Q42：至少 8 位，同时有字母和数字），同时生成待绑定的 2FA 密钥。可以重来（再设一次会换掉密码和待绑定的密钥） */
  public AdminAuthService.NewSecret setPassword(String token, String password, String ip) {
    gate(ip);
    long staffId = usable(token).staffId();
    return tx.execute(st -> {
      StaffAuthRepo.Staff s = valid(token, staffId);
      String problem = passwordProblem(password);
      if (problem != null) throw new BizException(400, "PASSWORD_WEAK", problem);
      repo.setPassword(s.id(), Passwords.hash(password));
      byte[] secret = Totp.newSecret();
      repo.setPending(s.id(), cipher.encrypt(s.id(), secret));
      return new AdminAuthService.NewSecret(Totp.otpauthUri(AdminAuthService.ISSUER, s.email(), secret), Totp.base32(secret));
    });
  }

  /** 密码规则（S-Q42，和门户一致）：8～64 位，同时有字母和数字；不对返回提示，对了返回 null */
  static String passwordProblem(String p) {
    if (p == null || p.length() < 8) return "密码至少 8 位，同时有字母和数字";
    if (p.length() > 64) return "密码最多 64 位";
    boolean letter = false, digit = false;
    for (char c : p.toCharArray()) {
      if (Character.isLetter(c)) letter = true;
      if (Character.isDigit(c)) digit = true;
    }
    return letter && digit ? null : "密码至少 8 位，同时有字母和数字";
  }

  /** 输 Authenticator 上的码：对了才激活（已邀请 → 在职），邀请链接用掉。之后照常从登录页登录 */
  public void confirm(String token, String code, String ip) {
    gate(ip);
    // 全局锁顺序（StaffService.lockTarget）：激活的是超管时会进"在职超管"那一段，先锁在职超管集合，再锁他这一行。
    // 无效、作废、用过、过期的链接先报掉，不去锁超管集合（未登录接口，PR #13 运维安全审查 🟢1）；看一眼邀请、员工行都在事务外（规则 15 #10）
    StaffAuthRepo.Invite peek = usable(token);
    StaffAuthRepo.StaffRow who = repo.staffRow(peek.staffId());
    Long saRoleId = who != null && "sa".equals(who.roleCode()) ? Long.valueOf(who.roleId()) : null;
    // 原来是 @Transactional(noRollbackFor = BizException.class)：业务拒绝时照样提交，提交后再抛
    BizException[] refused = {null};
    tx.executeWithoutResult(st -> {
      try {
        confirmTx(token, code, ip, peek.staffId(), saRoleId);
      } catch (BizException e) {
        refused[0] = e;
      }
    });
    if (refused[0] != null) throw refused[0];
  }

  private void confirmTx(String token, String code, String ip, long staffId, Long saRoleId) {
    boolean saLocked = saRoleId != null;
    // 锁住整段超管行，并记下锁住时谁是"已邀请"（下面首位超管作废其余邀请用这份结果，不在锁员工行之后再去锁超管那一段）
    List<StaffAuthRepo.SaRow> saRows = saLocked ? repo.lockSuperAdminRows(saRoleId) : List.of();
    StaffAuthRepo.Staff s = valid(token, staffId);
    // 看一眼之后、锁住之前被改成了超管：没拿超管集合的锁，照全局顺序作废这次（和 lockTarget 一样，锁后核对），请对方重试
    if ("sa".equals(s.roleCode()) && !saLocked) throw new BizException(409, "STATE_CHANGED", "账号刚被管理员改过，请刷新后再试");
    if (s.passwordHash() == null || s.totpPendingEnc() == null) throw new BizException(400, "PASSWORD_REQUIRED", "请先设置密码");
    byte[] pending = cipher.decrypt(s.id(), s.totpPendingEnc());
    long step = Totp.verify(pending, code, clock.instant(), null);
    if (step < 0) throw new BizException(401, "BAD_TOTP", "2FA 码不对或已过期，请看 Authenticator 上最新的码");
    LocalDateTime now = now();
    if (!repo.useInvite(Tokens.sha256(token.strip()), now) || !repo.activate(s.id(), cipher.encrypt(s.id(), pending), step)) {
      throw new BizException(409, "INVITE_USED", "已激活，请登录");
    }
    audit.write(new Entry(Actor.staff(s.id(), s.name()), AdminAuthService.CATEGORY, "staff", String.valueOf(s.id()), "接受邀请", Map.of("status", "INVITED"),
        Map.of("status", "ACTIVE", "2fa", Audit.CHANGED), null, ip, null, false));
    // 首位超管激活了（激活后在职超管只有这一个）：crm admin-init 换邮箱重跑留下的其余"已邀请"超管行一并作废，
    // 免得以后有人对它"重发邀请"又多出一个超管（PR #11 运维安全复审 🟢3）。已有在职超管时正常邀请的超管不受影响。
    // 注意：这里认"首位"只靠"激活后在职超管数 == 1"，不看是不是 bootstrap 建的。所以所有超管都被停用后，
    // 再正常邀请的超管激活时也会走这段、作废其余"已邀请"超管——基本只在 bootstrap 场景出现，可以接受（PR #11 测试复审 🟢4）
    // 并发：activeSuperAdmins() 是不加锁的 COUNT。两个"已邀请"超管几乎同时激活时，可能都数到 2、都不清理（两人都留在职），
    // 或互相等对方的行锁、一边死锁回滚后重试；不会多停掉在职的人（voidInvited 只改 INVITED 行）。admin-init 同一时刻只有一条有效链接，
    // 所以 bootstrap 场景碰不到，可以接受（PR #11 运维安全终审 🟢4）
    if ("sa".equals(s.roleCode()) && repo.activeSuperAdmins() == 1) {
      // 其余"已邀请"的超管：取上面锁住时的结果（这些行一直锁着，只有本事务能改；自己这一行刚激活，按员工号排除）
      List<Long> others = saRows.stream().filter(r -> r.id() != s.id() && "INVITED".equals(r.status())).map(StaffAuthRepo.SaRow::id).toList();
      for (long other : others) {
        repo.revokeInvites(other, now);
        // 作废后是单独的状态"邀请已作废"（VOIDED），不算已禁用、不能恢复（Amos 12-10 按默认）；详情里的原因、时间、经办人取这一条审计
        if (repo.voidInvited(other)) {
          audit.write(new Entry(Actor.staff(s.id(), s.name()), AdminAuthService.CATEGORY, "staff", String.valueOf(other), VOID_ACTION,
              Map.of("status", "INVITED"), Map.of("status", "VOIDED", "activatedBy", s.id()), null, ip, VOID_REASON, true));
        }
      }
    }
  }
}
