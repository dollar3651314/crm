package app.crm.tradeacct.web;

import app.crm.common.web.ClientIp;
import app.crm.identity.api.PortalCustomerId;
import app.crm.mtsync.api.MtSync;
import app.crm.tradeacct.internal.AccountTypeService;
import app.crm.tradeacct.internal.MtLiveService;
import app.crm.tradeacct.internal.MtOpenService;
import app.crm.tradeacct.internal.TradeNotices;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 门户交易账号页（B2-3）。第 2 轮 🔴1/🟡2：回应只给客户能用的东西——登录号、状态、我方账号类型（码和名称）；
 * 不返回开户单自增 id、OPN 单号、初始密码、<b>MT5 组名</b>（组是我方内部配置）。密码由客户自己设：{@code POST /{login}/password}（CU-08）。
 * <p>第 2 批开户缺口：账号列表加 {@code openedAt}（开户时间，UTC，前端按服务器时区显示）、{@code equity} 净值、{@code positions} 持仓数、{@code liveAt}（这两个数从 MT5 取的时刻，
 * UTC；取不到三项都是 null，{@link MtLiveService}）；整体加 {@code serverName}（MT5 服务器名，配置项）；{@code paused} 同时反映人工开关和网关断开（AC-03-06）；
 * 开户单加 {@code failReason}（没成功的大白话原因分类：MT5_REFUSED / GATEWAY / VOID）。
 */
@RestController
@RequestMapping("/api/portal/accounts")
public class PortalAccountsController {
  private final MtOpenService open;
  private final MtSync sync;
  private final AccountTypeService types;
  private final MtLiveService live;

  public PortalAccountsController(MtOpenService open, MtSync sync, AccountTypeService types, MtLiveService live) {
    this.live = live;
    this.open = open;
    this.sync = sync;
    this.types = types;
  }

  public record OpenRequest(String type, Integer leverage) {}

  public record PasswordRequest(String type, String password) {}

  @GetMapping("/types")
  public Map<String, Object> types() {
    return Map.of("items", types.list(true).stream().map(types::portalView).toList());
  }

  @GetMapping
  public Map<String, Object> list() {
    long customerId = PortalCustomerId.current();
    Map<String, Object> m = new LinkedHashMap<>();
    Map<String, AccountTypeService.Type> byCode = new LinkedHashMap<>();
    for (AccountTypeService.Type t : types.list(false)) byCode.put(t.code(), t);
    m.put("accounts", sync.accountsOf(customerId).stream().map(a -> {
      Map<String, Object> o = new LinkedHashMap<>();
      AccountTypeService.Type t = a.get("typeCode") == null ? null : byCode.get(String.valueOf(a.get("typeCode")));
      o.put("login", a.get("login"));
      o.put("type", t == null ? null : t.code());
      o.put("typeNameZh", t == null ? null : t.nameZh());
      o.put("typeNameEn", t == null ? null : t.nameEn());
      o.put("leverage", a.get("leverage"));
      // crm-mt5-sync-guard#1：同步时在 MT5 找不到 → 余额、信用不给旧快照（null），unsynced = true，页面显示"未同步 / 取不到"
      boolean unsynced = a.get("missingSince") != null;
      MtLiveService.Live l = "ACTIVE".equals(a.get("status")) ? live.of(((Number) a.get("login")).longValue()) : null;
      // crm-regression-fix-b#1 第 6 项：余额和净值同一时刻从 MT5 取（以前余额用每 10 分钟同步一次的快照，划转后净值新、余额旧）；取不到再用快照
      o.put("balance", unsynced ? null : l != null && l.balance() != null ? l.balance() : a.get("balance"));
      o.put("credit", unsynced ? null : a.get("credit"));
      o.put("unsynced", unsynced);
      o.put("status", a.get("status"));
      o.put("openedAt", a.get("openedAt"));
      o.put("equity", l == null ? null : l.equity());
      // 界面改版 PR2（后端展示项第 3 节，Q6）：浮动盈亏 = 净值 − 余额 − 信用，三项同一时刻从 MT5 取；净值或余额取不到 → null（页面"—"）。
      // 余额用 MT5 实时回的，不拿同步快照顶（快照和净值不是同一时刻，相减会出假盈亏）
      o.put("floatingPl", unsynced || l == null ? null : app.crm.common.metrics.DisplayMetrics.floatingPl(l.equity(), l.balance(), l.credit()));
      o.put("positions", l == null ? null : l.positions());
      o.put("liveAt", l == null ? null : l.at());
      return o;
    }).toList());
    m.put("orders", open.customerOrders(customerId).stream().map(r -> {
      Map<String, Object> o = new LinkedHashMap<>();
      o.put("type", r.get("type"));
      o.put("typeNameZh", r.get("typeNameZh"));
      o.put("typeNameEn", r.get("typeNameEn"));
      o.put("status", r.get("status"));
      o.put("login", r.get("login"));
      o.put("createdAt", r.get("createdAt"));
      o.put("failReason", "REFUSED".equals(r.get("status")) ? TradeNotices.openFail((String) r.get("error")).name() : null);
      o.put("message", switch (String.valueOf(r.get("status"))) {
        case "DONE" -> "已开户";
        case "REFUSED" -> "开户未成功";
        case "MANUAL" -> "开户处理中，客服会联系你";
        default -> "处理中";
      });
      return o;
    }).toList());
    m.put("paused", open.paused());
    m.put("serverName", open.serverName());
    // crm-proto-gap#1 第 4 项：每人最多几个交易账号在后台"系统参数"改，页面按这个数显示名额、灰按钮（不再写死 5）
    m.put("accountLimit", open.accountLimit());
    return m;
  }

  @PostMapping
  public Map<String, Object> open(@RequestBody OpenRequest req, HttpServletRequest http) {
    MtOpenService.Result r = open.openByType(PortalCustomerId.current(), req == null ? null : req.type(), req == null ? null : req.leverage(),
        ClientIp.of(http));
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("status", r.status());
    m.put("login", r.login());
    m.put("message", "DONE".equals(r.status()) ? "开户成功" : "UNKNOWN".equals(r.status()) ? "开户处理中，客服会联系你" : "开户未成功，请联系客服");
    return m;
  }

  /**
   * 客户给自己的交易账号设 MT5 主密码 / 只读密码（CU-08、R-03-12）：body {@code {"type":"main|investor","password":"…"}}。
   * 别人的、不存在的登录号 404；密码不合策略 400 PASSWORD_WEAK（不调 MT5）；MT5 拒绝 400 PASSWORD_REJECTED；没改成 502。回应里没有密码。
   */
  @PostMapping("/{login}/password")
  public Map<String, Object> password(@PathVariable long login, @RequestBody PasswordRequest req, HttpServletRequest http) {
    open.changePassword(PortalCustomerId.current(), login, req == null ? null : req.type(), req == null ? null : req.password(), ClientIp.of(http));
    return Map.of("ok", true, "message", "密码已修改");
  }
}
