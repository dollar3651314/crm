package app.crm.approval.api;

import java.util.Collection;
import java.util.Set;

/**
 * 看审批单的员工的客户数据范围（R-31-02、TZ-9；crm-scope-fix#1）：一张单涉及的客户（{@link ApprovalTypeHandler#involvedCustomers}）
 * <b>都</b>在范围里才算看得到；不涉及客户的单（系统类、配置类）只按审批类型的权限点。
 * 由后台按员工的数据范围（全部 / 本团队 / 名下）实现；{@link #ALL} 只给超管、全部范围和不经后台的系统路径用。
 */
public interface CustomerScope {
  /** 全部范围：什么客户都看得到 */
  CustomerScope ALL = new CustomerScope() {
    @Override
    public boolean seesAll() {
      return true;
    }

    @Override
    public Set<Long> visible(Collection<Long> customerIds) {
      return Set.copyOf(customerIds);
    }
  };

  /** 是不是全部范围（是就不用逐个查客户） */
  boolean seesAll();

  /** customerIds 里在范围内的那些（不存在的客户不算在范围内）；一条查询查完 */
  Set<Long> visible(Collection<Long> customerIds);
}
