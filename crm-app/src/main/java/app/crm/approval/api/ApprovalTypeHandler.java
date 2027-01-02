package app.crm.approval.api;

import java.util.List;

/**
 * 审批类型处理器：以后各批的 KYC、出金、IB 申请……各写一个 Spring Bean 实现它，再往 {@code approval_type} 插一行
 * （类型码、审核权限点、时限），审批中心的代码和表都不用改。审批中心按类型码找处理器；没有处理器的类型不能建单。
 *
 * <p>全局锁顺序（项目地图"不能破坏的约定"）：… → 员工行 → <b>业务单</b>（{@link #lockSubject}）→ 审批单 → 审批步骤 / 挂起原因。
 * 审批中心在锁审批单之前调 {@link #lockSubject}；处理器的其他方法被调用时业务单、审批单都已锁住，在同一个事务里。
 */
public interface ApprovalTypeHandler {
  /** 类型码（approval_type.type） */
  String type();

  /**
   * 先锁业务单（例如出金单 FOR UPDATE OF w），技术方案 05-5"先锁出金单，再锁审批单"。没有业务单的类型不用实现。
   * 返回锁住时读到的东西（处理器自己定的类型，可以为 null），审批中心原样交回 {@link #onApproved} / {@link #onRejected}：
   * 后面要用业务单的状态就用这一份，<b>不要在锁审批单之后再对业务单加锁读</b>（层序上是"审批单 → 业务单"，锁顺序机器检查 LockOrderTest 会报；
   * 初跑查出 KYC 通过 / 驳回时重锁认证单，Amos 2026-12-12 定改成传结果）
   */
  default Object lockSubject(Approval a) {
    return null;
  }

  /**
   * 这张单涉及的客户号：审批人不能是其中任何一位客户本人（R-16-06、技术方案 8.5；员工档案关联的客户号。Amos 2026-12-18 定邮箱全系统唯一后员工和客户不会同邮箱，不再加"邮箱相同"）。
   * <b>没有默认实现</b>：每个类型都要想清楚、写出来（没有客户的返回空列表）。审批中心另有通用判断（发起人是客户、客户号等于审批人关联的客户号），
   * 处理器忘了报也拦得住发起的那位客户（PR #17 运维安全审查 🟡2）
   */
  List<Long> involvedCustomers(Approval a);

  /**
   * 通过：交回原流程（R-16-08）。原流程这一刻的校验不过就抛 {@link app.crm.common.error.BizException}：整个事务回滚，
   * 单子留在审核中，审批中心回 409 HANDLER_REJECTED 并带上原因。subject 是 {@link #lockSubject} 锁住时返回的那一份。
   */
  void onApproved(Approval a, Reviewer by, Object subject);

  /**
   * 通过 / 驳回时这种类型自己发通知吗（说明书 32 的 E-39："各类型按自己的事件发（E-05、E-06、E-10、E-14……）；没有单独事件的通知提交人站内信"）。
   * true = 类型在 {@link #onApproved} / {@link #onRejected} 里自己发（出金两审通过时不发，E-14）；false = 通知中心给员工发起人写一条 E-39 站内信。
   * <b>没有默认实现</b>：每个类型都要想清楚（第 1 批 D3a）。
   */
  boolean notifiesOwnResult();

  /**
   * 这一刻"通过"要不要写说明（第 5 批 B5-4，R-11-12：提佣重算不一致或异常超阈值 → 红条，"通过"要再确认并写说明）。
   * 返回 null = 不用；返回非空 = 要写说明的原因（审批中心没收到说明就回 409 {@code APPROVE_NOTE_REQUIRED}，单子留在审核中）。
   * 在审批中心锁好业务单、审批单之后调，subject 是 {@link #lockSubject} 的结果；只许普通读本事务没加锁的表（LockOrder 规则 8）。
   */
  default String approveNoteRequired(Approval a, Object subject) {
    return null;
  }

  /**
   * 这一位能不能审这张单，类型自己的规则（第 7 批 B7-5 #161 复审 🟡1：孤儿付款复核要排除导入人，管理员除外）。
   * 返回 null = 不拦；返回原因码 = 拦（领取、通过、驳回都拦，列表"去审"置灰），回 409 原因码、提示用 {@link #reviewerBlockedText}。
   * 在审批中心的通用判断（权限、发起人、客户本人）之后调；只许普通读本事务没加锁的表（LockOrder 规则 8）。
   */
  default String reviewerBlocked(Reviewer r, Approval a) {
    return null;
  }

  /**
   * 同 {@link #reviewerBlocked}，在审批事务里（领取、通过、驳回）调，subject 是 {@link #lockSubject} 锁住时返回的那一份：类型规则要的数据从加锁读里拿，
   * 不在这里普通读（规则 15：锁完审批单之后普通读定快照，后面通过时还要加锁；crm-rule15-legacy#1）。
   * 实现了 {@link #reviewerBlocked} 的类型必须同时实现这一个（ApprovalCenterUnitTest 检查），默认不拦
   */
  default String reviewerBlockedLocked(Reviewer r, Approval a, Object subject) {
    return null;
  }

  /** {@link #reviewerBlocked} 原因码的提示文字 */
  default String reviewerBlockedText(String code) {
    return code;
  }

  /**
   * 管理员按 {@link #reviewerBlockedLocked} 本该被拦、因为是管理员才放行时，审计 after 里"管理员单人完成"的说明（crm-batch-b#7：管理员审自己导入 / 记下的差异的调账）；
   * 不是这种情况回 null。审批事务里调（领取、通过、驳回），subject 同 {@link #reviewerBlockedLocked}，不普通读
   */
  default String adminAloneText(Reviewer r, Approval a, Object subject) {
    return null;
  }

  /** 驳回（原因已校验必填）：交回原流程。subject 是 {@link #lockSubject} 锁住时返回的那一份 */
  default void onRejected(Approval a, Reviewer by, String reason, Object subject) {}

  /**
   * 金额类审批通过的金额（B6-10，说明书 32 的 E-46 / E-47、技术方案 98 的 N13）：出金、调账、提佣返回单上的金额（绝对值，USDT），别的类型返回 null。
   * 在 {@link #onApproved} 之后、同一事务里调，subject 是 {@link #lockSubject} 锁住时读到的（金额不再普通读）。
   */
  default java.math.BigDecimal approvedAmount(Approval a, Object subject) {
    return null;
  }

  /** 撤回（旧入口：拿不到 lockSubject 的结果；新代码用下面带 subject 的重载） */
  default void onWithdrawn(Approval a) {}

  /** 撤回，subject 是 {@link #lockSubject} 锁住时返回的那一份；默认退回旧入口，已有处理器不用改。 */
  default void onWithdrawn(Approval a, Object subject) {
    onWithdrawn(a);
  }

  /** 哪些状态下发起人能撤回（R-16-07）：默认只有待领取；出金在审核中、已挂起时也能撤（R-05-09、R-05-10） */
  default boolean withdrawableIn(String status) {
    return Approval.PENDING.equals(status);
  }

  /**
   * 通过时会不会产生"生效时刻"（R-16-10：IB 申请、方案和额度复核、应用到 IB / 更换方案、换上级 / 改上级）。是的话夏令时结束那一小时（按 MT5 时钟，
   * 墙上 08:00～08:59 两遍）"通过"变灰、{@link ApprovalCenter#approve} 回 409 {@code DST_END_HOUR}（34 的 T-11；第 5 批派工前接上，Amos 2026-12-20 定 Q2 A）。
   * 返回 true 的处理器在 {@link #onApproved} 里<b>只用</b> {@code app.crm.common.time.EffectiveTime#forReview()} 取生效时刻（技术方案 10.5），不自己拿时钟。
   */
  default boolean producesEffectiveTime() {
    return false;
  }

  /**
   * 能不能由系统撤回（{@link ApprovalCenter#withdrawBySystem}，crm-sync-baseline#3）：只给没有业务单要锁、业务对象由调用方自己作废的类型打开。
   * 系统撤回不调 lockSubject / onWithdrawn。默认不能
   */
  default boolean systemWithdrawable() {
    return false;
  }
}
