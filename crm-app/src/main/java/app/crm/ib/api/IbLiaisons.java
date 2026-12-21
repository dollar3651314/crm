package app.crm.ib.api;

/**
 * IB 的对接销售（第 5 批 B5-9；说明书 R-12-06、R-12-11）。{@code ib_node.liaison_sales_id}：成为 IB 时记客户档案上的销售，
 * 之后换客户的销售不改它，只在离职交接时一起换；为空（这一列加上之前就有的 IB）按 IB 本人客户档案上的销售算。表归 ib，别的模块经这里改。
 */
public interface IbLiaisons {
  /** 这位员工是几个 IB 的对接销售（交接核对清单用；空的按 IB 本人客户档案上的销售算） */
  long countOf(long staffId);

  /**
   * 离职交接：对接销售是 {@code fromStaff} 的 IB 全部换成 {@code toStaff}，返回换了几个。必须在交接的事务里调（客户行已按 id 升序锁过）；
   * 空的不用改（它们跟着 IB 本人客户档案上的销售走，交接已经把客户改给了接手人）。
   */
  int handover(long fromStaff, long toStaff);
}
