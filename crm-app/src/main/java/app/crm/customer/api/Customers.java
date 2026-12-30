package app.crm.customer.api;

import java.time.LocalDateTime;

/**
 * 客户（说明书 30 的 3.9；本批只有注册、认证需要的字段）。别的模块只通过这个接口读写客户，不碰表（ModuleBoundaryTest）。
 * 时间都是 UTC；状态见 {@link #REGISTERED}、{@link #ACTIVE}、{@link #DISABLED}。
 */
public interface Customers {
  /** 已注册（未认证）：注册成功后的初始状态（AC-01-01） */
  String REGISTERED = "REGISTERED";
  /** 正常（认证通过） */
  String ACTIVE = "ACTIVE";
  /** 已禁用（客服禁用；认证结果照记，解禁后回到认证过的状态，AC-02-59） */
  String DISABLED = "DISABLED";

  /** 注册来源（ref_source，第 2 批 B1）：推广链接（Cookie，或 /promo 失败时前端带 promoVia=LINK 提交的码） */
  String REF_LINK = "PROMO_LINK";
  /** 注册来源：客户手填的推广码 */
  String REF_CODE = "PROMO_CODE";
  /** 注册来源：自然流量（没有有效的推广码） */
  String REF_NATURAL = "NATURAL";
  /** 注册来源：IB 的"邀请下级 IB"链接（第 5 批 B5-6，R-07-05、AC-01-03；同时自动生成 IB 申请单） */
  String REF_INVITE = "IB_INVITE";

  /** 客户的公开视图（不含密码哈希、证件号这类不给别的模块看的东西） */
  record Customer(long id, String no, String email, String name, String countryCode, String status, Long parentIbId, Long salesId, boolean kycLocked,
      int failedCount, LocalDateTime lockedUntil, LocalDateTime createdAt) {
    /**
     * 审计经办人 / 审批发起人显示名（audit_log.actor_name、approval.initiator_name 都非空）：姓名空白时用客户号。
     * 门户注册不收姓名、KYC 通过也不回写，自己注册的客户姓名就是空的（crm-nameless-withdraw#1；以前开户、改杠杆、提佣各自兜底，出金漏了 → 500）
     */
    public String auditName() {
      return name == null || name.isBlank() ? no : name;
    }
  }

  /**
   * 注册时写进去的东西；parentIbId、salesId、promoCode 由注册流程按推广链接算好。
   * <p>客户号不由调用方给：{@link #create} 自己生成（{@link CustomerNo}，随机、不查库）。{@code passwordHash} 先算好再进事务
   * （PR #23 联合审查 🟡1：BCrypt 约 70 毫秒，放在事务里就白占着连接）。
   */
  record NewCustomer(String email, String emailLc, String passwordHash, String countryCode, String name, Long parentIbId, Long salesId,
      String refSource, String promoCode, String ip, LocalDateTime now) {}

  /**
   * 新建，客户号在这里生成（{@link CustomerNo}）：撞了客户号唯一键就换一个号重插，最多 5 次，用完抛 {@link CustomerNoExhaustedException}（回 500）。
   * 邮箱唯一键冲突照旧抛 DuplicateKeyException，由调用方转成"已注册"。生成号不查库，所以可以在事务里调（不借第二个连接）。
   */
  long create(NewCustomer c);

  /** 按小写邮箱找；没有返回 null */
  Customer byEmailLc(String emailLc);

  /** 按客户号（库里存的形式，先用 {@link CustomerNo#normalize} 规范化）找；没有返回 null。普通读，不加锁（crm-sim-console#2：测试环境页造成交前查目标） */
  Customer byNo(String customerNo);

  /** 按客户号找；没有抛 404 */
  Customer get(long id);

  /** 邮箱验证通过的时刻（注册时验证码验过才算） */
  void markEmailVerified(long id, LocalDateTime atUtc);

  /**
   * crm-proto-gap-2 新 13：注册时手填的推广码无效——记下原文（去首尾空白，超过 64 字截断）和原因（{@code PromoCodes.BAD_FORMAT / NOT_FOUND / IB_DISABLED}），
   * 只给后台看（客户列表筛选、档案），客户那边不提示
   */
  void markBadPromo(long id, String rawCode, String reason);

  /** 登录成功：清空错误次数和锁定 */
  void loginOk(long id, LocalDateTime atUtc);

  /** 登录成功不重置锁定（锁定期间输对也不让进），只在锁定过期后的下一次成功时清 */
  boolean locked(Customer c, LocalDateTime atUtc);

  /** 连错 3 次驳回后锁住补件入口（AC-02-07）；后台重置后放开 */
  void setKycLocked(long id, boolean locked);

  /** 门户语言（R-01-09，B1）：只许 zh / en；注册时、客户切换语言时写 */
  void setPortalLang(long id, String lang);

  /** 门户语言；没记过（B1 之前注册的）是 null */
  String portalLang(long id);

  /** 改状态（客服禁用 / 解禁） */
  void setStatus(long id, String status, String byType, Long byId, LocalDateTime atUtc);

  /**
   * 给客户（含 IB 本人）写一条门户站内信（customer_notice，说明书 32 的 TZ-1；第 2 批开户 / 改杠杆 / 改 MT5 密码起经这里写，
   * 不再跨模块直接写表）。标题最多 200 字、正文最多 2000 字（表的列宽），超了截短。已禁用的客户不写（TZ-7），返回 false。
   */
  boolean addNotice(long customerId, String event, String titleZh, String titleEn, String bodyZh, String bodyEn);


  /**
   * 在调用方事务里锁这个客户行（{@code SELECT … FOR UPDATE OF c}，全局锁顺序"客户行"层，排在"钱包"之前；第 3 批 B3-3 登记）。
   * 给回调入账用：同一客户的几笔入金排队，事务里第一件事就锁（在建钱包、建入金单之前，免得入金单的外键先给客户行加了共享锁、两边再升级成排他锁互等）。
   * 必须在事务里调，否则抛 {@code IllegalTransactionStateException}；没有这个客户回 404。
   */
  void lockForUpdate(long id);

  /** 锁住时读到的客户行 + 认证过没有（{@code kyc_verified_at} 不空） */
  record Locked(Customer customer, boolean kycVerified) {}

  /**
   * 同 {@link #lockForUpdate}，顺带把锁住的这一行返回（第 5 批 B5-6 IB 申请通过：锁客户行后要用最新的认证状态、默认上级，
   * 不能再普通读，LockOrder 规则 8）。必须在事务里调；没有这个客户回 404。
   */
  Locked lockAndRead(long id);

  /**
   * 在<b>自己的新事务</b>（REQUIRES_NEW）里：第一步锁这位客户的客户行，再跑 body（写这位客户的站内信之类），提交（#177 方向 B）。
   * 给提交后监听器（AFTER_COMMIT）、几位客户各发一条的地方用：一位一个事务，不会同时拿着几位客户的锁互等。
   * body 只许写这一位客户的带客户外键的行。
   */
  void inOwnTxLocked(long customerId, Runnable body);

  /**
   * #177 方向 B：按 id 升序锁一组客户行（去重、跳过 null 和本事务已锁过的）。凡一个事务要写几位客户的带客户外键的行（站内信、业绩……），
   * 第一步用它把这几位一起锁上，免得两个事务各锁一位再互等。必须在事务里调；有不存在的客户回 404。
   * 本事务已锁过比这组里最小 id 还大的客户时抛 {@link CustomerLocks.OrderRetry}（顺序已经乱了，调用方在最外层事务边界整体重试，见 {@link CustomerLocks#retrying}）。
   */
  void lockAll(java.util.Collection<Long> ids);

  /**
   * #177 方向 B 复审 ②：锁本人和上级 IB（升序）。{@code guessedParent} 是事务外普通读到的上级；锁住本人后按<b>锁住时</b>读到的上级核对：
   * 一样（或新上级比已锁的都大，可以接着按升序锁）就返回锁住的行；新上级比已锁的小 → 抛 {@link CustomerLocks.OrderRetry}，
   * 调用方在最外层事务边界整体回滚重试（带上 {@link CustomerLocks.OrderRetry#parentIbId()} 作为新的猜测）。
   */
  Locked lockWithParent(long id, Long guessedParent);

  /** 认证过没有（普通读，页面提示用） */
  boolean kycVerified(long id);

  /** 最近一次改邮箱的时刻（UTC，第 7 批 B7-7）；没改过或没有这个客户是 null。出金提交判"改邮箱后 N 小时内不能出金"用 */
  LocalDateTime emailChangedAt(long id);

  /**
   * 改客户的默认上级（{@code customer.parent_ib_id} 存的是上级 IB 的<b>客户 id</b>，空 = 没有上级；第 5 批 B5-6 IB 申请通过时、
   * B5-7 换上级时调，任务书 -6 Q7 A）。调用方先锁好客户行。
   */
  void setParentIb(long id, Long parentIbCustomerId, LocalDateTime atUtc);

  /**
   * 记首次入金（技术方案 5.7"第一次入金：同一事务（先锁客户行）在 {@code ftd_deposit_id} 为空时写它和 {@code ftd_at_utc}"；第 3 批 B3-3 登记）。
   * 先锁客户行，再只在 {@code ftd_deposit_id IS NULL} 时写这两列；返回 true = 这笔就是首次入金（调用方据此写首次入金业绩事件、发首次入金通知），
   * false = 客户已经有首次入金，什么都没改。冲正清空 FTD 见 {@link #clearFirstDeposit}。
   *
   * <p><b>调用顺序</b>（回调入账同一个事务里，按全局锁顺序"客户行 → 钱包"）：{@link #lockForUpdate} → 建钱包 → 建入金单
   * → <b>本方法</b> → {@code WalletOps.credit}。本方法也锁客户行，所以一定要在 {@code credit}（锁钱包行）之前调，放在后面 {@code LockOrderTest} 规则 1 报逆序。
   * 必须在事务里调，否则抛 {@code IllegalTransactionStateException}；没有这个客户回 404。
   *
   * @param depositId 这笔入金单的 id（{@code fund_tx.id}）
   * @param atUtc 到账时刻（UTC）
   */
  boolean markFirstDeposit(long id, long depositId, LocalDateTime atUtc);

  /**
   * 同 {@link #markFirstDeposit}，调用方事务<b>已经锁着</b>这位客户的客户行，不再重锁（入金入账：锁客户行后先加锁读回调记录，
   * 再重锁客户行会排在「回调记录」层之后，违反锁顺序；规则 15 #8，crm-rule15-legacy#1 PR②）。本事务没锁这位客户抛 {@link IllegalStateException}
   */
  boolean markFirstDepositLocked(long id, long depositId, LocalDateTime atUtc);

  /**
   * 冲正掉首次入金时清空 FTD（技术方案 5.7"冲正掉 FTD 那一笔时两列清空，下一笔到账的入金成为新的 FTD"、7.7、说明书 R-04-13；第 3 批 B3-4 登记）。
   * 先锁客户行，只在 {@code ftd_deposit_id = depositId} 时把 {@code ftd_deposit_id}、{@code ftd_at_utc} 清空；返回 true = 被冲正的就是当前 FTD
   * （调用方据此再写一条"首次入金冲正"业绩事件），false = 这笔不是当前 FTD（或已经清过），什么都没改。不往回改冲正前已有的别的入金。
   *
   * <p><b>调用顺序</b>（冲正回调同一个事务里）：{@link #lockForUpdate} → {@code FundTxService.markReversed}（返回 false 说明已冲正过，到此为止）
   * → <b>本方法</b> → {@code ReconDiffs.record}（"TopUP 冲正"）→ {@code PerfEvents.record}（入金冲正；本方法返回 true 时再写首次入金冲正）。
   * 冲正不动钱、不锁钱包；本方法锁的是"客户行"层，同一事务里锁钱包（或更后面的层）之后再调，{@code LockOrderTest} 规则 1 报逆序。
   * 必须在事务里调，否则抛 {@code IllegalTransactionStateException}；没有这个客户回 404。
   *
   * @param depositId 被冲正的入金单 id（{@code fund_tx.id}）
   */
  boolean clearFirstDeposit(long id, long depositId);
}
