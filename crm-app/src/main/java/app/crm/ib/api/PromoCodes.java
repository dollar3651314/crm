package app.crm.ib.api;

import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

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

  /**
   * 一个有效的推广码：IB 的<b>客户号</b>（ib_node.customer_id，不是节点号）、码（大写）、这个 IB 自己的销售（没有就是空）、
   * IB 的姓名和邮箱（只用来算打码名 {@code MaskedName}，不往外给）
   */
  record Resolved(long customerId, String code, Long ownerSalesId, String ibName, String ibEmail) {}

  /** 按推广码找；空串、不存在、IB 节点停用、IB 的客户账号被禁用（AC-01-04）都返回空（不抛错，AC-01-54 要能照常提交） */
  Optional<Resolved> resolve(String code);

  /** {@link #whyInvalid} 的原因：格式不对（全角、中间有空格、太长等，去首尾空白、转大写后不是 IB + 8 位十六进制） */
  String BAD_FORMAT = "BAD_FORMAT";
  /** {@link #whyInvalid} 的原因：格式对，但没有这个码 */
  String NOT_FOUND = "NOT_FOUND";
  /** {@link #whyInvalid} 的原因：码在，但 IB 节点停用或 IB 的客户账号被禁用 */
  String IB_DISABLED = "IB_DISABLED";

  /**
   * crm-proto-gap-2 新 13：手填的推广码为什么无效——只给后台标注用，<b>不回给客户</b>（客户那边照常注册、不提示，防探测哪些码有效）。
   * 没填（空、只有空白）或有效 → 空；否则 {@link #BAD_FORMAT} / {@link #NOT_FOUND} / {@link #IB_DISABLED}。
   */
  Optional<String> whyInvalid(String code);

  /** 推广码的格式：IB + 8 位十六进制（大写；{@link #codeFor} 只生成这种） */
  Pattern FORMAT = Pattern.compile("IB[0-9A-F]{8}");

  /** 去空白、转大写后符合 {@link #FORMAT} 的码；空、太长、格式不对返回空（第 2 轮 🟡7：以前超过 24 个字直接 500） */
  static Optional<String> normalize(String code) {
    if (code == null || code.length() > 64) return Optional.empty();
    String c = code.strip().toUpperCase(Locale.ROOT);
    return FORMAT.matcher(c).matches() ? Optional.of(c) : Optional.empty();
  }

  /**
   * 记一次链接落地，返回要写进 Cookie 的令牌。<b>码无效（格式不对、不存在、IB 停用）不落库、返回空</b>（第 2 轮 🟡7：
   * 以前无效码也记，不登录就能一直往库里写）；调用方据此不改 Cookie，之前点过的有效链接照旧生效。
   */
  Optional<String> remember(String code, String ip);

  /** 邀请码的格式：IV + 12 位十六进制（大写；{@link #inviteCodeFor} 只生成这种） */
  Pattern INVITE_FORMAT = Pattern.compile("IV[0-9A-F]{12}");

  /**
   * "邀请下级 IB"链接落地（R-07-05，第 5 批 B5-6）：按邀请码找 IB，记一次（和推广链接同一张表、同一个 Cookie，种类记"邀请下级 IB"），返回令牌。
   * 码无效（格式不对、不存在、IB 停用、IB 客户被禁用）不落库、返回空。注册时按这个令牌：上级 = 这个 IB（和推广链接一样），另外自动生成 IB 申请单。
   */
  Optional<String> rememberInvite(String inviteCode, String ip);

  /** 给 IB 生成邀请码（IV + 12 位十六进制）；已有就返回原来的 */
  String inviteCodeFor(long ibId);

  /** Cookie 里的令牌是"邀请下级 IB"链接、30 天内、IB 还有效 → 邀请人；别的都返回空 */
  Optional<Resolved> inviterFromToken(String token);

  /** Cookie 里的令牌 → 当时点的那个码（30 天内有效）；过期、认不出返回空 */
  Optional<Resolved> fromToken(String token);

  /** 给 IB 生成一个推广码（IB + 8 位十六进制，约 43 亿个，不可枚举；撞了就再试）；IB 已经有码就返回原来的 */
  String codeFor(long ibId);
}
