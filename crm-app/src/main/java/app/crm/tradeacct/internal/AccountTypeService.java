package app.crm.tradeacct.internal;

import app.crm.admin.api.AdminContext;
import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 开户账号类型（第 2 轮 🔴B）：名称、MT5 组、杠杆档位、客户是否可见，超管维护、★审计。
 * 客户开户只选类型和档位内的杠杆，组由类型决定。杠杆档只许 1～1000（和 MT5 / mt5-sim 一致）。门户只看类型码和名称（{@link #portalView}），不看组。
 */
@Service
public class AccountTypeService {
  private final JdbcTemplate jdbc;
  private final Audit audit;
  private final Clock clock;

  public AccountTypeService(JdbcTemplate jdbc, Audit audit, Clock clock) {
    this.jdbc = jdbc;
    this.audit = audit;
    this.clock = clock;
  }

  public record Type(String code, String nameZh, String nameEn, String group, List<Integer> tiers, boolean visible, int sort) {}

  public List<Type> list(boolean onlyVisible) {
    return jdbc.query("SELECT code, name_zh, name_en, mt_group, leverage_tiers, visible, sort FROM mt_account_type"
        + (onlyVisible ? " WHERE visible=1" : "") + " ORDER BY sort, code", (rs, i) -> new Type(rs.getString(1), rs.getString(2), rs.getString(3),
        rs.getString(4), tiers(rs.getString(5)), rs.getBoolean(6), rs.getInt(7)));
  }

  public Type get(String code) {
    List<Type> l = jdbc.query("SELECT code, name_zh, name_en, mt_group, leverage_tiers, visible, sort FROM mt_account_type WHERE code=?",
        (rs, i) -> new Type(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), tiers(rs.getString(5)), rs.getBoolean(6), rs.getInt(7)),
        code == null ? "" : code.strip().toUpperCase());
    if (l.isEmpty()) throw new BizException(400, "ACCOUNT_TYPE_INVALID", "请选择账号类型");
    return l.get(0);
  }

  /** 门户开户用：必须可见，杠杆必须在档位内 */
  public Type resolveForOpen(String code, int leverage) {
    Type t = get(code);
    if (!t.visible()) throw new BizException(400, "ACCOUNT_TYPE_INVALID", "这个账号类型暂不可选");
    if (!t.tiers().contains(leverage)) throw new BizException(400, "LEVERAGE_TIER", "杠杆不在这个账号类型的可选档位内");
    return t;
  }

  @Transactional
  public Map<String, Object> save(AdminContext ctx, String code, String nameZh, String nameEn, String group, List<Integer> tiers, Boolean visible,
      Integer sort, String reason) {
    String c = code == null ? "" : code.strip().toUpperCase();
    if (!c.matches("[A-Z][A-Z0-9_]{1,31}")) throw new BizException(400, "TYPE_CODE_INVALID", "类型码只能是大写字母、数字、下划线");
    String zh = nameZh == null ? "" : nameZh.strip();
    String en = nameEn == null ? "" : nameEn.strip();
    String g = group == null ? "" : group.strip();
    if (zh.isEmpty() || en.isEmpty() || g.isEmpty()) throw new BizException(400, "TYPE_FIELDS_REQUIRED", "名称和 MT5 组都要填");
    if (tiers != null && tiers.stream().anyMatch(x -> x != null && (x < MtOpenService.LEV_MIN || x > MtOpenService.LEV_MAX))) {
      throw new BizException(400, "LEVERAGE_TIER_RANGE", "杠杆档位要在 1～" + MtOpenService.LEV_MAX + " 之间（MT5 不收更高的）");
    }
    List<Integer> ts = tiers == null ? List.of() : tiers.stream().filter(x -> x != null).distinct().sorted().toList();
    if (ts.isEmpty()) throw new BizException(400, "LEVERAGE_TIERS_REQUIRED", "至少要有一个杠杆档位");
    // ★ 高危：原因必填（和后台页面同一条规则，C108；后台 MT5 页面第 2 批加）
    String why = reason == null ? "" : reason.strip();
    if (why.isEmpty()) throw new BizException(400, "REASON_REQUIRED", "改账号类型要写原因");
    List<Map<String, Object>> old = jdbc.query("SELECT name_zh, name_en, mt_group, leverage_tiers, visible, sort FROM mt_account_type WHERE code=?",
        (rs, i) -> Map.of("nameZh", rs.getString(1), "nameEn", rs.getString(2), "group", rs.getString(3), "tiers", rs.getString(4),
            "visible", rs.getBoolean(5), "sort", rs.getInt(6)), c);
    String tierText = String.join(",", ts.stream().map(String::valueOf).toList());
    if (old.isEmpty()) {
      jdbc.update("INSERT INTO mt_account_type (code, name_zh, name_en, mt_group, leverage_tiers, visible, sort, created_by, created_at) VALUES (?,?,?,?,?,?,?,?,?)",
          c, zh, en, g, tierText, Boolean.TRUE.equals(visible), sort == null ? 0 : sort, ctx.staffId(), ClockConfig.utc(clock));
    } else {
      jdbc.update("UPDATE mt_account_type SET name_zh=?, name_en=?, mt_group=?, leverage_tiers=?, visible=?, sort=?, updated_by=?, updated_at=? WHERE code=?",
          zh, en, g, tierText, Boolean.TRUE.equals(visible), sort == null ? 0 : sort, ctx.staffId(), ClockConfig.utc(clock), c);
    }
    audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "系统", "mt_account_type", c, old.isEmpty() ? "新增账号类型" : "改账号类型",
        old.isEmpty() ? Map.of() : old.get(0), Map.of("nameZh", zh, "group", g, "tiers", tierText, "visible", Boolean.TRUE.equals(visible)),
        Map.of(), ctx.ip(), why, true));
    return Map.of("code", c, "ok", true);
  }

  private static List<Integer> tiers(String csv) {
    List<Integer> l = new ArrayList<>();
    if (csv == null) return l;
    for (String p : csv.split(",")) {
      try {
        l.add(Integer.parseInt(p.strip()));
      } catch (NumberFormatException ignore) {
        // 脏数据跳过
      }
    }
    return l;
  }

  /** 门户看的账号类型：类型码、名称、可选杠杆。<b>不给 MT5 组</b>（组名是我方内部配置，客户只认我方类型） */
  public Map<String, Object> portalView(Type t) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("code", t.code());
    m.put("nameZh", t.nameZh());
    m.put("nameEn", t.nameEn());
    m.put("tiers", t.tiers());
    return m;
  }

  /** 后台（XT-02 维护页）看的账号类型：带 MT5 组 */
  public Map<String, Object> view(Type t) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("code", t.code());
    m.put("nameZh", t.nameZh());
    m.put("nameEn", t.nameEn());
    m.put("group", t.group());
    m.put("tiers", t.tiers());
    m.put("visible", t.visible());
    m.put("sort", t.sort());
    return m;
  }
}
