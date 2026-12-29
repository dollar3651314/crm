package app.crm.mtsync.api;

/**
 * MT5 同步（B2-2）。别的模块只通过这里：同步、记本方变更、开户成功后落账号快照。
 * <p>本方操作（开户、改杠杆）先调 {@link #noteLocalChange}，同步时看到同样的变化就归到 CRM，不再告警（技术方案 04-2 的"本方操作不算异常"）。
 */
public interface MtSync {
  /** 一次同步的结果；error 只在 FAILED 时有值（已去掉堆栈，只留一句话） */
  record Run(long id, String trigger, int accounts, int groups, int symbols, int changes, String result, String error) {}

  /**
   * 同步一次：组、品种、账号快照，比对出变更、写 {@code mt_change}，按规则生成 / 合并 {@code mt_alert}。
   * 同步失败不抛异常给调用方以外的路径：立即同步接口拿到 FAILED 和一句话原因。
   */
  Run sync(String trigger);

  /** 本方操作的变更先记一条 {@code mt_change}（source=CRM），同步时用来对账，避免把自己的操作当成外部改动告警 */
  void noteLocalChange(String kind, long login, String field, String before, String after, String ref);

  /** 本方单据失败 / 被驳回 / 撤回 / 人工标失败时，把这张单（ref）还没对上的本方记录作废（IGNORED），免得留在对账窗口里把外部真改动吞掉（🟡7） */
  void voidLocalChanges(String ref);

  /**
   * 开户成功后落账号快照（客户、我方账号类型、组、杠杆、开户时间）；余额等下一轮同步补。typeCode 可空（后台直接指定组的旧入口）。
   * openedAt 是开户时间（UTC，开户单发给 MT5 的时刻）：只在快照里还没有时写（同步先建了快照、带了 MT5 注册时间的不覆盖）。
   */
  void upsertLocalAccount(long login, long customerId, String typeCode, String group, int leverage, java.time.LocalDateTime openedAt);

  /** 某个客户的交易账号（门户“我的交易账号”用；别的模块不直接读 mt_account）。每行有 login、typeCode（我方账号类型码，可空）、group（MT5 组，只给后台和内部用，门户不回）、leverage……、missingSince（crm-mt5-sync-guard#1：同步时在 MT5 找不到的起始时刻，平时为空） */
  java.util.List<java.util.Map<String, Object>> accountsOf(long customerId);
}
