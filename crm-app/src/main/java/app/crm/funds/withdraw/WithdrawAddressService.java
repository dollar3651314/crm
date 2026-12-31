package app.crm.funds.withdraw;

import app.crm.admin.api.AdminContext;
import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.common.web.DataScope;
import app.crm.customer.api.Customers;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 6 批 B6-11b 客户档案"银行和钱包地址"块：出金钱包地址（KH-06 看）和停用出金地址（KH-07★）。依据：流程 20 客户档案；说明书 31、36 的 MG-2（停用地址记审计；查看不单独留痕）；
 * 原型 内部后台.html 银行和钱包地址标签（链、地址、首次使用、状态、"停用…"）和 addrStop 弹窗（高危：停用后客户不能再往这个地址出金，在途的出金不受影响；原因必填）。
 * <p>系统没有"地址簿"：客户每次出金时自己填地址（原型："客户在门户出金时添加"），所以地址列表取这位客户的出金单（每个链 + 地址一行，首次使用 = 最早那张单）。
 * <p>同一个地址怎么认：TRC20 区分大小写；ERC20、BSC 的 0x 地址不分大小写（按小写比），不然换个大小写就绕过停用。
 * <p>地址一律只回前 6 后 4（LB-11、#144 审查 🟡1，crm-scope-fix#1）：有 KH-06 也一样；停用按列表给的 {@code ref}（这位客户用过这个地址的那张出金单的 id）认地址，
 * 不收地址原文——这样只有 KH-07 没有 KH-06 的人也没法拿接口试地址（#144 审查 🟡3：以前按地址停，404 / 409 / 200 能试出客户用没用过、停没停过某个地址）。
 * <p>停用后通知客户 E-51（说明书 32，agents main 0a9adf0（#379））：站内信 + 邮件，地址前 6 后 4，不带原因；客户已禁用不发（TZ-7）。
 */
@Service
public class WithdrawAddressService {
  private static final DateTimeFormatter WALL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private final JdbcTemplate jdbc;
  private final Audit audit;
  private final Clock clock;
  private final Customers customers;
  private final TemplateMailer mailer;

  public WithdrawAddressService(JdbcTemplate jdbc, Audit audit, Clock clock, Customers customers, TemplateMailer mailer) {
    this.jdbc = jdbc;
    this.audit = audit;
    this.clock = clock;
    this.customers = customers;
    this.mailer = mailer;
  }

  /** 比较用的地址：TRC20 原样，0x 地址转小写 */
  static String key(String chain, String address) {
    String a = address == null ? "" : address.strip();
    return "TRC20".equals(chain) ? a : a.toLowerCase(Locale.ROOT);
  }

  /**
   * 链族（#144 审查 🔴1，Amos 12-22 确认）：0x 地址在 EVM 链（ERC20、BSC 及以后加的 EVM 链）之间是同一把私钥、同一个钱包，
   * 停用一处全部拦；TRC20 单独一族。比对按"链族 + 规范化地址"。
   */
  static String family(String chain) {
    return "TRC20".equals(chain) ? "TRON" : "EVM";
  }

  /** 门户出金提交时核：这个地址（同链族里任何一条链上）被停用了没有 */
  boolean blocked(long customerId, String chain, String address) {
    String fam = family(chain);
    List<String> chains = jdbc.queryForList("SELECT chain FROM withdraw_address_block WHERE customer_id = ? AND address = ?", String.class, customerId,
        key(chain, address));
    return chains.stream().anyMatch(c -> family(c).equals(fam));
  }

  /** 地址列表：这位客户出金单里用过的地址（前 6 后 4），首次使用倒序（新的在前）；ref = 首次用这个地址的那张出金单，停用时传回来 */
  public Map<String, Object> list(AdminContext ctx, long customerId) {
    checkVisible(ctx, customerId, "GET /api/admin/customers/{id}/withdraw-addresses");
    Map<String, Map<String, Object>> byKey = new LinkedHashMap<>();
    Map<String, String> full = new LinkedHashMap<>(); // 比对停用记录用的原文（不回给前端）
    jdbc.query("SELECT f.to_chain, f.to_address, f.created_at, f.id FROM fund_tx f WHERE f.customer_id = ? AND f.type = 'WITHDRAW' AND f.to_address IS NOT NULL"
        + " ORDER BY f.created_at, f.id", rs -> {
          String chain = rs.getString(1);
          String addr = rs.getString(2);
          String first = wall(rs.getTimestamp(3).toLocalDateTime());
          long ref = rs.getLong(4);
          String id = chain + "|" + key(chain, addr);
          full.putIfAbsent(id, addr);
          byKey.computeIfAbsent(id, k -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ref", ref);
            m.put("chain", chain);
            m.put("address", mask(addr));
            m.put("firstUsedAt", first);
            m.put("blocked", false);
            return m;
          });
        }, customerId);
    jdbc.query("SELECT chain, address, created_at, reason FROM withdraw_address_block WHERE customer_id = ?", rs -> {
      String fam = family(rs.getString(1));
      for (Map.Entry<String, Map<String, Object>> e : byKey.entrySet()) {
        Map<String, Object> m = e.getValue();
        String c = (String) m.get("chain");
        if (family(c).equals(fam) && key(c, full.get(e.getKey())).equals(rs.getString(2)) && !Boolean.TRUE.equals(m.get("blocked"))) {
          m.put("blocked", true);
          m.put("blockedAt", wall(rs.getTimestamp(3).toLocalDateTime()));
        }
      }
    }, customerId);
    List<Map<String, Object>> items = new ArrayList<>(byKey.values());
    java.util.Collections.reverse(items);
    return Map.of("items", items);
  }

  /**
   * 停用（KH-07★）：ref 是地址列表给的那张出金单（只认这位客户的出金单）；原因必填；已停用的 409。
   * 不收地址原文（#144 审查 🟡3，crm-scope-fix#1）：地址由服务端按 ref 从出金单上取，返回里也不带地址。
   */
  @Transactional
  public Map<String, Object> block(AdminContext ctx, long customerId, Long ref, String reason) {
    String why = reason == null ? "" : reason.strip();
    if (why.isEmpty()) throw new BizException(400, "REASON_REQUIRED", "请填写原因");
    if (why.codePointCount(0, why.length()) > 500) throw new BizException(400, "REASON_TOO_LONG", "原因最多 500 个字");
    // #177 方向 B：第一句锁客户行（后面插停用记录、写站内信都带客户外键）
    customers.lockForUpdate(customerId);
    List<Map<String, Object>> rows = ref == null ? List.of()
        : jdbc.queryForList("SELECT f.to_chain, f.to_address FROM fund_tx f WHERE f.id = ? AND f.customer_id = ? AND f.type = 'WITHDRAW' AND f.to_address IS NOT NULL",
            ref, customerId);
    if (rows.isEmpty()) throw new BizException(404, "ADDRESS_NOT_FOUND", "这位客户没有用过这个出金地址");
    String c = String.valueOf(rows.get(0).get("to_chain"));
    String address = String.valueOf(rows.get(0).get("to_address"));
    String k = key(c, address);
    if (blocked(customerId, c, k)) throw new BizException(409, "ADDRESS_ALREADY_BLOCKED", "这个地址已经停用了"); // 同链族别的链上停过也算
    LocalDateTime now = ClockConfig.utc(clock);
    try {
      jdbc.update("INSERT INTO withdraw_address_block (customer_id, chain, address, reason, staff_id, created_at) VALUES (?, ?, ?, ?, ?, ?)", customerId, c, k, why,
          ctx.staffId(), now);
    } catch (DuplicateKeyException e) {
      throw new BizException(409, "ADDRESS_ALREADY_BLOCKED", "这个地址已经停用了");
    }
    audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "客户资料", "customer", String.valueOf(customerId), "停用出金地址", null,
        Map.of("chain", c, "address", mask(address), "ref", ref), Map.of("reason", why), ctx.ip(), why, true)); // 审计里也只留前 6 后 4，原文按 ref 查出金单
    notifyCustomer(customerId, c, address);
    return Map.of("blocked", true, "blockedAt", wall(now));
  }

  /** 数据范围（和 CustomerProfileService.checkVisible 一样：范围外和不存在一样 404，存在的记越权访问）。停用由控制器在开事务之前调（writeAlone 借第二个连接，事务里不许调，约定第 33 条） */
  void checkVisible(AdminContext ctx, long customerId, String api) {
    DataScope.Clause scope = ctx.scope("c.sales_id");
    List<Object> args = new ArrayList<>(scope.args());
    args.add(customerId);
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM customer c WHERE " + scope.sql() + " AND c.id = ?", Integer.class, args.toArray());
    if (n != null && n > 0) return;
    Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE id = ?", Integer.class, customerId);
    if (exists != null && exists > 0) {
      audit.writeAlone(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "账号与权限", "customer", String.valueOf(customerId), "越权访问", null, null,
          Map.of("api", api, "why", "不在数据范围"), ctx.ip(), null, false));
    }
    throw new BizException(404, "CUSTOMER_NOT_FOUND", "客户不存在");
  }

  /** E-51：站内信（文字照说明书 32 原文，和出金其他站内信一样写在代码里）+ 邮件（模板 CUST_WITHDRAW_ADDRESS_DISABLED）；客户已禁用两样都不发 */
  private void notifyCustomer(long customerId, String chain, String address) {
    String masked = mask(address);
    Customers.Customer c = customers.get(customerId);
    if (Customers.DISABLED.equals(c.status())) return;
    customers.addNotice(customerId, "E-51", "出金地址已停用", "Withdrawal address disabled",
        "你的 " + chain + " 出金地址 " + masked + " 已被停用，之后不能再出金到这个地址；在途的出金不受影响。如果不是你要求的，请联系客服。",
        "Your " + chain + " withdrawal address " + masked + " has been disabled. You can no longer withdraw to it; withdrawals already in progress are not affected."
            + " If you did not request this, please contact support.");
    mailer.send(TemplateKey.CUST_WITHDRAW_ADDRESS_DISABLED, c.email(), MailVars.of().put("chain", chain).put("addressMasked", masked));
  }

  /** 前 6 后 4（36 的 MG-7，和出金通知同一写法） */
  static String mask(String address) {
    if (address == null || address.length() <= 12) return address == null ? "—" : address;
    return address.substring(0, 6) + "…" + address.substring(address.length() - 4);
  }

  private static String wall(LocalDateTime utc) {
    return ServerTime.toWall(utc.toInstant(ZoneOffset.UTC)).format(WALL);
  }
}
