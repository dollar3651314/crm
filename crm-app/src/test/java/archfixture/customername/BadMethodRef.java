package archfixture.customername;

import app.crm.customer.api.Customers;
import java.util.List;

/** 反例：方法引用 Customer::name 一样算 */
public class BadMethodRef {
  List<String> names(List<Customers.Customer> l) {
    return l.stream().map(Customers.Customer::name).toList();
  }
}
