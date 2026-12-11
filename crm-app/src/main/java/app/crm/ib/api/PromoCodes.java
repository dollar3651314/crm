package app.crm.ib.api;

import java.time.Duration;
import java.util.Optional;

/**
 * IB 推广码和推广链接（说明书 01 的 R-01-01～R-01-03、10；流程 ⑦；AC-01-51～54）。
 * <ul>
 *   <li>码不存在、IB 已停用 → 当没填（{@link #resolve} 返回空），注册照常提交、来源记自然流量（AC-01-54、S-Q41）。</li>
 *   <li>手填的码优先于链接（D-Q6，AC-01-53）；链接之间以最后一次为准（AC-01-51）。</li>
 *   <li>链接落地后服务端记 30 天（{@code promo_link} 表 + 一个只有令牌的 Cookie），过期就当没点过（AC-01-52）。</li>
 * </ul>
 * 本接口不判断"IB 能否推广"以外的事：销售归谁、上级是谁由注册流程按这里返回的 ibId 去查。
 */
public interface PromoCodes {
  /** 链接记多久（AC-01-52：30 天） */
  Duration REMEMBER = Duration.ofDays(30);

  /** 一个有效的推广码：IB 的<b>客户号</b>（ib_node.customer_id，不是节点号）、码（大写）、这个 IB 自己的销售（没有就是空） */
  record Resolved(long customerId, String code, Long ownerSalesId) {}

  /** 按推广码找；空串、不存在、IB 停用都返回空（不抛错，AC-01-54 要能照常提交） */
  Optional<Resolved> resolve(String code);

  /** 记一次链接落地，返回要写进 Cookie 的令牌；code 无效也记（点了才会有"最后一次"），但注册时解析会当没填 */
  String remember(String code, String ip);

  /** Cookie 里的令牌 → 当时点的那个码（30 天内有效）；过期、认不出返回空 */
  Optional<Resolved> fromToken(String token);

  /** 给 IB 生成一个推广码（IB + 8 位十六进制，约 43 亿个，不可枚举；撞了就再试）；IB 已经有码就返回原来的 */
  String codeFor(long ibId);
}
