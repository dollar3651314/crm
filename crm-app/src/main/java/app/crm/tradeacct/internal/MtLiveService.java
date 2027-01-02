package app.crm.tradeacct.internal;

import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.mtsync.api.GatewayResult;
import app.crm.mtsync.api.MtGatewayClient;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 门户交易账号页的实时数（原型"MT5 账号"页：净值、持仓数，"打开页面时从 MT5 取，10 秒内不重复取"；R-15-03 / AC-15-03 有持仓先确认）。
 * 经网关调两条查询命令 {@code user/account/get}（取 Equity）、{@code position/get_total}（取 total），都在网关白名单里、不是"推断实现"的命令。
 * 每个登录号缓存 {@link #CACHE_SECONDS} 秒；网关报 MT5 断开、查询失败时不抛错，返回 null（页面显示"—"，改杠杆弹窗写通用提醒），不影响列表。
 * 只读不写，不记任何东西。
 */
@Service
public class MtLiveService implements app.crm.tradeacct.api.LiveCache, app.crm.tradeacct.api.LiveFunds {
  private static final Logger log = LoggerFactory.getLogger(MtLiveService.class);
  /** 同一个登录号多久内不重复取 */
  static final int CACHE_SECONDS = 10;
  /** 缓存最多放多少个登录号（满了整个清掉重来，免得无限长） */
  static final int CACHE_MAX = 5000;

  /**
   * 一个账号的实时数：equity 净值（美元两位小数）、positions 持仓笔数、at 取数时刻（UTC）；
   * balance 余额（同一条 user/account/get 的 Balance，两位小数；MT5 没给是 null，页面退回同步来的余额）——crm-regression-fix-b#1 第 6 项
   */
  public record Live(BigDecimal equity, Integer positions, LocalDateTime at, BigDecimal balance, BigDecimal credit) {
    /** 没有信用的（老调用方、单测） */
    public Live(BigDecimal equity, Integer positions, LocalDateTime at, BigDecimal balance) {
      this(equity, positions, at, balance, null);
    }
  }

  private final MtGatewayClient gateway;
  private final Clock clock;
  private final Map<Long, Live> cache = new ConcurrentHashMap<>();

  public MtLiveService(MtGatewayClient gateway, Clock clock) {
    this.gateway = gateway;
    this.clock = clock;
  }

  /** 取一个账号的净值、持仓数；取不到返回 null */
  public Live of(long login) {
    LocalDateTime now = ClockConfig.utc(clock);
    Live hit = cache.get(login);
    if (hit != null && hit.at().isAfter(now.minusSeconds(CACHE_SECONDS))) return hit;
    if (!gateway.connected()) return null;
    try {
      GatewayResult acc = gateway.call("user/account/get", Map.of("login", login));
      GatewayResult pos = gateway.call("position/get_total", Map.of("login", login));
      if (!acc.done() || !pos.done() || acc.answer() == null || pos.answer() == null) return null;
      tools.jackson.databind.JsonNode e = acc.answer().path("Equity");
      BigDecimal eq = e.isNumber() ? e.decimalValue() : e.isString() ? new BigDecimal(e.asString().strip()) : null;
      tools.jackson.databind.JsonNode t = pos.answer().path("total");
      Integer total = t.isNumber() ? t.asInt() : t.isString() ? Integer.valueOf(t.asString().strip()) : null;
      if (eq == null || total == null) return null;
      tools.jackson.databind.JsonNode b = acc.answer().path("Balance");
      BigDecimal bal = b.isNumber() ? b.decimalValue() : b.isString() ? new BigDecimal(b.asString().strip()) : null;
      // 界面改版 PR2：同一条回包里的 Credit（信用），门户浮动盈亏 = 净值 − 余额 − 信用（DisplayMetrics Q6）
      tools.jackson.databind.JsonNode cr = acc.answer().path("Credit");
      BigDecimal credit = cr.isNumber() ? cr.decimalValue() : cr.isString() ? new BigDecimal(cr.asString().strip()) : null;
      Live l = new Live(eq.setScale(2, java.math.RoundingMode.HALF_UP), total, now, bal == null ? null : bal.setScale(2, java.math.RoundingMode.HALF_UP),
          credit == null ? null : credit.setScale(2, java.math.RoundingMode.HALF_UP));
      if (cache.size() >= CACHE_MAX) cache.clear();
      cache.put(login, l);
      return l;
    } catch (BizException | NumberFormatException e) {
      log.warn("取 MT5 {} 的净值 / 持仓失败：{}", login, e.getMessage());
      return null;
    }
  }

  @Override
  public Funds funds(long login) {
    Live l = of(login);
    return l == null ? null : new Funds(l.equity(), l.balance(), l.credit());
  }

  @Override
  public void forget(long login) {
    cache.remove(login);
  }

  /** 测试用：清缓存 */
  public void forget() {
    cache.clear();
  }
}
