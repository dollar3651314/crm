package app.crm.funds.api;

import app.crm.admin.api.AdminContext;
import app.crm.common.web.Paging;
import java.math.BigDecimal;
import java.util.Map;

/**
 * 调账（B4-3；说明书 13 的 R-13-08 / R-13-09、技术方案 7.6）。
 *
 * <p>调账单是 {@code fund_tx} 的 {@link FundTxType#ADJUSTMENT}，只动主钱包。发起时不冻结；通过时普通加走
 * {@link WalletOps#credit}（有欠款先还），普通减走 {@link WalletOps#debit}（再查一次可用），扣回走
 * {@link WalletOps#claw}（扣到可用为 0，余下记欠款）。审批由审批中心类型 {@code ADJUSTMENT} 接管。
 */
public interface AdjustmentOps {
  String ADJUSTMENT_NOT_FOUND = "ADJUSTMENT_NOT_FOUND";
  String ADJUSTMENT_STATE = "ADJUSTMENT_STATE";
  String DIRECTION_INVALID = "DIRECTION_INVALID";
  String SOURCE_INVALID = "SOURCE_INVALID";
  String DIFF_REQUIRED = "DIFF_REQUIRED";
  String DIFF_NOT_FOUND = "DIFF_NOT_FOUND";
  String DIFF_STATE = "DIFF_STATE";
  String REASON_REQUIRED = "REASON_REQUIRED";

  String ADD = "ADD";
  String SUBTRACT = "SUBTRACT";
  String NORMAL = "NORMAL";
  String CLAWBACK = "CLAWBACK";
  /** 第 6 批 B6-6 补加（AC-06-53）：MT5 → 钱包划转标失败后 MT5 又出现这笔（"MT5 有、crm 没完成"改判完成后），把没进钱包的钱加回主钱包；只能加、必须关联改判过的差异 */
  String ADD_BACK = "ADD_BACK";

  /** 按客户号发起（后台页面）。 */
  long create(AdminContext ctx, String customerNo, String direction, BigDecimal amount, String source, Long reconDiffId, String reason);

  /** 按客户 id 发起（入金异常记录发起补差调账用，调用方已经校验过客户）。 */
  long createForCustomer(AdminContext ctx, long customerId, String direction, BigDecimal amount, String source, Long reconDiffId,
      String reason);

  /**
   * 补单调账（B4-4）：只由 B4-3「入金异常 → 发起补差」调用，普通加、来源 NORMAL、不关联对账差异。
   * 建单时在 fund_tx 写 makeup=1；24 小时内这笔入账受出金限制，审批流程与普通调账相同。
   */
  long createMakeupForCustomer(AdminContext ctx, long customerId, BigDecimal amount, String reason);

  Paging.Page<Map<String, Object>> list(AdminContext ctx, Integer size, String after, String status, String source);

  Map<String, Object> detail(long id, AdminContext ctx);
}
