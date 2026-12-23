package app.crm.admin.auth;

import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code crm admin-ip list | add | remove}（prod-blockers#1）：生产的后台 IP 白名单是空表时一律拒绝登录（{@link AdminAuthService#ipAllowed}），
 * 第一行只能从服务器上写进去。关卡同 {@link OpsController}（本机来源 + 容器里的随机令牌）；宿主机脚本已核对执行人。
 * <ul>
 *   <li>add：必须正好是一个 IP 或网段（{@link IpAllowCheck#parseRow}，和启动校验、登录时同一规则）；太宽的拒绝（{@link IpRanges#tooBroad}：
 *       {@code 0.0.0.0/0}、{@code ::/0} 等于不设白名单，IPv4 短于 /8、IPv6 短于 /16 也拒）；同一写法已有 → 409。审计「后台 IP 白名单·添加」（高危）。</li>
 *   <li>remove：按写法删；删的是最后一行且没带 {@code allowEmpty} → 409 {@code LAST_ROW}（删完生产后台谁都登不进）。审计「后台 IP 白名单·删除」（高危）。</li>
 *   <li>被拒（经办人不合格、写法不对、太宽）记「拒绝·服务器命令」，什么都不写进表。</li>
 * </ul>
 * 新接口放新类（OpsController 不再加方法）。
 */
@RestController
class IpAllowOpsController {
  record Req(String action, String cidr, String note, Boolean allowEmpty, String operator, Map<String, String> identity) {}

  static final int NOTE_MAX = 128;

  private final OpsController ops;
  private final Reset2faService reset;
  private final IpAllowOpsRepo repo;
  private final Audit audit;
  private final Clock clock;

  IpAllowOpsController(OpsController ops, Reset2faService reset, IpAllowOpsRepo repo, Audit audit, Clock clock) {
    this.ops = ops;
    this.reset = reset;
    this.repo = repo;
    this.audit = audit;
    this.clock = clock;
  }

  @PostMapping("/internal/ops/admin-ip")
  Map<String, Object> handle(@RequestBody Req r, HttpServletRequest req) {
    ops.check(req);
    String action = r.action() == null ? "" : r.action();
    if (action.equals("list")) return Map.of("rows", rows());
    if (!action.equals("add") && !action.equals("remove")) throw new BizException(400, "BAD_ACTION", "只认 list、add、remove");
    String cmd = "admin-ip " + action;
    try {
      Reset2faService.checkOperator(r.operator());
    } catch (BizException e) {
      reset.serverRefused(cmd, r.operator(), e.getMessage(), OpsController.identity(r.identity()));
      throw e;
    }
    String cidr = r.cidr() == null ? "" : r.cidr().strip();
    if (action.equals("add")) return add(cmd, cidr, r);
    return remove(cmd, cidr, r);
  }

  private Map<String, Object> add(String cmd, String cidr, Req r) {
    Optional<IpRanges> parsed = IpAllowCheck.parseRow(cidr);
    if (parsed.isEmpty()) refuse(cmd, r, 400, "BAD_CIDR", "\"" + Reset2faService.clip(Reset2faService.visible(cidr), 64) + "\" 不是一个 IP 或网段（一次只写一个，例如 203.0.113.7 或 203.0.113.0/24）");
    Optional<String> wide = parsed.get().tooBroad();
    if (wide.isPresent()) refuse(cmd, r, 400, "TOO_BROAD", wide.get() + " 太宽：等于不设白名单（IPv4 至少 /8、IPv6 至少 /16，只写办公室或你自己的出口地址）");
    String note = r.note() == null ? "" : r.note().strip();
    try {
      Reset2faService.checkChars("NOTE_INVALID", "--note", note);
    } catch (BizException e) {
      refuse(cmd, r, 400, e.code(), e.getMessage());
    }
    if (note.codePointCount(0, note.length()) > NOTE_MAX) refuse(cmd, r, 400, "NOTE_TOO_LONG", "--note 最多 " + NOTE_MAX + " 个字");
    if (!repo.insert(cidr, note, ClockConfig.utc(clock))) throw new BizException(409, "EXISTS", cidr + " 已经在白名单里");
    audit.write(new Entry(actor(r), AdminAuthService.CATEGORY, "admin_ip_allow", null, "后台 IP 白名单·添加", null, null, extra(r, "admin-ip add", cidr, note), null, null, true));
    return Map.of("rows", rows());
  }

  private Map<String, Object> remove(String cmd, String cidr, Req r) {
    List<IpAllowOpsRepo.Row> now = repo.rows();
    if (now.stream().noneMatch(x -> x.cidr().equals(cidr))) throw new BizException(404, "NOT_FOUND", "白名单里没有 \"" + Reset2faService.clip(Reset2faService.visible(cidr), 64) + "\"（照 crm admin-ip list 打出来的原样写）");
    if (now.size() == 1 && !Boolean.TRUE.equals(r.allowEmpty())) {
      throw new BizException(409, "LAST_ROW", "这是白名单的最后一行：删完生产后台谁都登不进（测试环境空表不限制）。确实要删就加 --allow-empty 再执行一次");
    }
    repo.delete(cidr);
    audit.write(new Entry(actor(r), AdminAuthService.CATEGORY, "admin_ip_allow", null, "后台 IP 白名单·删除", null, null, extra(r, "admin-ip remove", cidr, null), null, null, true));
    return Map.of("rows", rows());
  }

  private void refuse(String cmd, Req r, int status, String code, String why) {
    reset.serverRefused(cmd, r.operator(), why, OpsController.identity(r.identity()));
    throw new BizException(status, code, why);
  }

  /** 审计的动作、对象类型直接写在 audit.write 那一行（AuditLabelsTest 要静态算得出） */
  private static Actor actor(Req r) {
    return new Actor(Audit.ActorType.SERVER_CMD, null, Reset2faService.serverActorName(r.identity(), r.operator()));
  }

  private Map<String, Object> extra(Req r, String command, String cidr, String note) {
    Map<String, Object> extra = new LinkedHashMap<>(OpsController.identity(r.identity()));
    extra.put("command", command);
    extra.put("cidr", cidr);
    if (note != null) extra.put("note", note);
    extra.put("rowsAfter", repo.rows().size());
    return extra;
  }

  private List<Map<String, Object>> rows() {
    List<Map<String, Object>> out = new ArrayList<>();
    for (IpAllowOpsRepo.Row x : repo.rows()) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("cidr", x.cidr());
      m.put("note", x.note());
      m.put("createdAt", x.createdAt() == null ? null : x.createdAt().toString());
      out.add(m);
    }
    return out;
  }
}
