package archfixture.customername;

import app.crm.customer.api.Customers;

/** 反例：直接拿姓名拼文字（姓名为空时变成 "null · +10.00"） */
public class BadConcat {
  String summary(Customers.Customer c) {
    return c.name() + " · +10.00";
  }
}
