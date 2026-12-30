package archfixture.customername;

import app.crm.customer.api.Customers;

/** 正例：用 auditName()（姓名空时客户号），不报 */
public class GoodAuditName {
  String summary(Customers.Customer c) {
    return c.auditName() + " · +10.00";
  }
}
