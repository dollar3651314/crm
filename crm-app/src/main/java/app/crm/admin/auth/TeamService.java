package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 团队（第 5 批我方先给第 7 项，Q5 Amos 12-20 定 A；V43）：列表、新建（XT-01 ★：原因必填、二次确认、高危审计）。
 * 给员工设 / 换团队在 {@link StaffService#setTeam}（要锁员工行）。停用、改名本批不做（进待统一修复）。
 */
@Service
public class TeamService {
  private final TeamRepo repo;
  private final Audit audit;
  private final Clock clock;

  TeamService(TeamRepo repo, Audit audit, Clock clock) {
    this.repo = repo;
    this.audit = audit;
    this.clock = clock;
  }

  public List<Map<String, Object>> list() {
    return repo.list();
  }

  @Transactional
  public long create(AdminContext ctx, String name, String reason, boolean confirmed) {
    String why = Reasons.check(reason, "原因必填");
    if (!confirmed) throw new BizException(400, "CONFIRM_REQUIRED", "请先勾选二次确认");
    String n = name == null ? "" : name.strip();
    if (n.isEmpty() || n.length() > 64) throw new BizException(400, "NAME_INVALID", "团队名必填（最多 64 个字）");
    long id;
    try {
      id = repo.insert(n, ctx.staffId(), ClockConfig.utc(clock));
    } catch (DuplicateKeyException e) {
      throw new BizException(409, "TEAM_EXISTS", "团队名已存在");
    }
    audit.write(new Entry(Actor.staff(ctx.staffId(), ctx.name()), AdminAuthService.CATEGORY, "team", String.valueOf(id), "新建团队", null, Map.of("name", n), null,
        ctx.ip(), why, true));
    return id;
  }
}
