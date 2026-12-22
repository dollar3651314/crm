package app.crm.ib.internal;

import app.crm.common.error.BizException;
import app.crm.customer.api.MaskedName;
import app.crm.ib.api.IbTrees;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * IB 门户"名下客户"（第 5 批 B5-10；R-07-16、AC-36-03、AC-02-57、AC-17-53；接口写死 {@code GET /api/portal/ib/customers}）。
 *
 * <p>按交易账号列（原型 ibclients，FL-Q20）：当前归属段（{@code account_attr_log} 开着的段）挂在自己或下级 IB 名下的账号各一行；
 * 名下（默认上级是自己或下级）但还没有挂在这棵子树里的账号的客户，另列一行、账号为空（注册了还没开户的也看得到）。
 * 来源：直属（账号挂在自己名下、客户默认上级也是自己）/ 单独挂过来（账号挂在自己名下、客户默认上级不是自己）/ 经下级（挂在下级子树里，写经哪个直属下级）。
 *
 * <p>给别人看客户时只给打码：姓名 {@link MaskedName#of}（{@code R**}）、邮箱 {@link MaskedName#email}（{@code r***@example.com}）、
 * 认证只给"已认证 / 未认证"；没有手机、证件、金额、客户号、自增 id（C162）。账号类型给我方的类型名，不给 MT5 组名（门户约定，见编号泄露契约 B2-3）。
 * 不给下级是否被冻结佣金（R-17-06、AC-17-53）。不是 IB 回 404 NOT_IB。
 */
@Service
public class IbPortalCustomersService {
  private final JdbcTemplate jdbc;
  private final IbTrees trees;
  private final IbInviteService invites;
  private final java.time.Clock clock;

  public IbPortalCustomersService(JdbcTemplate jdbc, IbTrees trees, IbInviteService invites, java.time.Clock clock) {
    this.jdbc = jdbc;
    this.trees = trees;
    this.invites = invites;
    this.clock = clock;
  }

  public Map<String, Object> customers(long customerId) {
    return customers(customerId, null, null, null);
  }

  /**
   * 同上，按开户时间筛（第 6 批 B6-9g LB-2 / AC-35-06 L17）。名下客户是 IB 自己的客户目录，页面默认"全部"、不带时间参数
   * （LB-2 例外，同 L11 员工，主会话 12-22 定、报 Amos 作默认）；带了按 {@link app.crm.common.web.DayRange#ofAllowingAll}："全部"真不限时间。
   * 选了时间段时只列开户时间（mt_account.opened_at，UTC）在里面的账号行；没开户的那几行（没有开户时间）不列；统计按筛完的行算，回起止。
   * 列表本来就整批取出在内存里排序，时间段也在内存里筛，SQL 不变。
   */
  public Map<String, Object> customers(long customerId, String span, String from, String to) {
    boolean timed = !(span == null || span.isBlank()) || !(from == null || from.isBlank()) || !(to == null || to.isBlank());
    app.crm.common.web.DayRange range = timed ? app.crm.common.web.DayRange.ofAllowingAll(span, from, to, clock) : null;
    Long me = invites.activeNode(customerId);
    if (me == null) throw new BizException(404, "NOT_IB", "你还不是 IB");
    List<IbTrees.Node> tree = trees.subtree(me);
    // 子树里每个 IB → 经哪个直属下级（自己 → null）
    Map<Long, Long> parentOf = new HashMap<>();
    for (IbTrees.Node n : tree) parentOf.put(n.id(), n.parentId());
    Map<Long, IbTrees.Node> byId = new HashMap<>();
    for (IbTrees.Node n : tree) byId.put(n.id(), n);
    Map<Long, Long> viaOf = new HashMap<>();
    for (IbTrees.Node n : tree) {
      if (n.id() == me.longValue()) continue;
      long cur = n.id();
      // Long 不能用 != 比（缓存外的编号是不同对象）：按值比
      while (parentOf.get(cur) != null && parentOf.get(cur).longValue() != me.longValue()) cur = parentOf.get(cur);
      viaOf.put(n.id(), cur);
    }
    Map<Long, Long> nodeOfCustomer = new HashMap<>();
    for (IbTrees.Node n : tree) nodeOfCustomer.put(n.customerId(), n.id());
    Map<Long, String> viaName = new HashMap<>();
    if (!viaOf.isEmpty()) {
      Set<Long> vias = new HashSet<>(viaOf.values());
      String marks = String.join(",", vias.stream().map(x -> "?").toList());
      jdbc.query("SELECT n.id, c.name, c.email FROM ib_node n JOIN customer c ON c.id = n.customer_id WHERE n.id IN (" + marks + ")",
          rs -> {
            viaName.put(rs.getLong("id"), MaskedName.of(rs.getString("name"), rs.getString("email")));
          }, vias.toArray());
    }
    Map<String, String[]> types = accountTypes();
    String nodeMarks = String.join(",", tree.stream().map(x -> "?").toList());
    Object[] nodeIds = tree.stream().map(IbTrees.Node::id).toArray();
    long myCustomer = byId.get(me).customerId();

    List<Map<String, Object>> rows = new ArrayList<>();
    Set<Long> withAccount = new HashSet<>();
    jdbc.query("SELECT a.login, a.group_name, a.account_type_code, a.opened_at, l.ib_id, c.id AS cid, c.name, c.email, c.kyc_verified_at, c.parent_ib_id"
        + " FROM account_attr_log l JOIN mt_account a ON a.login = l.login JOIN customer c ON c.id = a.customer_id"
        + " WHERE l.effective_to_mt5_utc IS NULL AND l.ib_id IN (" + nodeMarks + ")", rs -> {
          long ib = rs.getLong("ib_id");
          long cid = rs.getLong("cid");
          withAccount.add(cid);
          Long parentCust = rs.getObject("parent_ib_id", Long.class);
          String source = ib == me ? (parentCust != null && parentCust == myCustomer ? "DIRECT" : "MOVED") : "SUB";
          String code = rs.getString("account_type_code");
          String[] t = code != null && types.containsKey("#" + code) ? types.get("#" + code) : types.get(rs.getString("group_name"));
          LocalDateTime opened = rs.getObject("opened_at", LocalDateTime.class);
          if (range != null && range.from() != null
              && (opened == null || opened.isBefore(range.startUtc()) || !opened.isBefore(range.endUtc()))) return;
          if (range != null && range.from() == null && opened != null && !opened.isBefore(range.endUtc())) return;
          rows.add(row(rs.getLong("login"), rs.getString("name"), rs.getString("email"), rs.getObject("kyc_verified_at") != null, t, source,
              ib == me ? null : viaName.get(viaOf.get(ib)), opened));
        }, nodeIds);
    // 名下（默认上级在子树里）但账号都不在这棵子树里的客户（还没开户、账号被单独挂走的）
    Object[] custIds = tree.stream().map(IbTrees.Node::customerId).toArray();
    jdbc.query("SELECT c.id, c.name, c.email, c.kyc_verified_at, c.parent_ib_id, c.created_at FROM customer c WHERE c.parent_ib_id IN (" + nodeMarks + ")", // customer.parent_ib_id 存上级的客户 id（Q7）

        rs -> {
          long cid = rs.getLong("id");
          if (withAccount.contains(cid)) return;
          // 选了时间段：没开户的没有开户时间，不列（"全部"照列）
          if (range != null && range.from() != null) return;
          Long ib = nodeOfCustomer.get(rs.getLong("parent_ib_id"));
          if (ib == null) return;
          rows.add(row(null, rs.getString("name"), rs.getString("email"), rs.getObject("kyc_verified_at") != null, null, ib == me.longValue() ? "DIRECT" : "SUB",
              ib == me.longValue() ? null : viaName.get(viaOf.get(ib)), null));
        }, custIds);
    rows.sort(Comparator.comparing((Map<String, Object> r) -> r.get("account") == null ? 1 : 0)
        .thenComparing(r -> String.valueOf(r.get("openedAt")), Comparator.reverseOrder()));
    long direct = rows.stream().filter(r -> !"SUB".equals(r.get("source"))).count();
    Map<String, Object> stats = new LinkedHashMap<>();
    stats.put("accounts", rows.stream().filter(r -> r.get("account") != null).count());
    stats.put("direct", direct);
    stats.put("viaSub", rows.size() - direct);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("items", rows);
    out.put("stats", app.crm.common.web.DayRange.withRange(stats, range));
    return out;
  }

  private static Map<String, Object> row(Long login, String name, String email, boolean verified, String[] type, String source, String via,
      LocalDateTime openedAt) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("account", login);
    m.put("client", MaskedName.of(name, email));
    m.put("email", MaskedName.email(email));
    m.put("kyc", verified ? "VERIFIED" : "NOT_VERIFIED");
    m.put("typeCode", type == null ? null : type[0]);
    m.put("typeZh", type == null ? null : type[1]);
    m.put("typeEn", type == null ? null : type[2]);
    m.put("source", source);
    m.put("via", via);
    m.put("openedAt", openedAt == null ? null : openedAt.withNano(0).toString().replace('T', ' '));
    return m;
  }

  /** 我方账号类型（码、中文名、英文名）：键 "#码"（开户时选的类型）和 MT5 组（老账号没记类型时按组找，一个组几个类型取排序最前的）；都没有给空（门户不给组名） */
  private Map<String, String[]> accountTypes() {
    Map<String, String[]> out = new HashMap<>();
    jdbc.query("SELECT mt_group, code, name_zh, name_en FROM mt_account_type ORDER BY sort, code", rs -> {
      String[] t = {rs.getString("code"), rs.getString("name_zh"), rs.getString("name_en")};
      out.put("#" + t[0], t);
      out.putIfAbsent(rs.getString("mt_group"), t);
    });
    return out;
  }
}
