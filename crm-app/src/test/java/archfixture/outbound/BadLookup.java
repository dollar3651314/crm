package archfixture.outbound;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/** 反例 #162 复审 🟡A P6：MethodHandles.Lookup.find* 按名字找方法再调（和反射一样，检查看不到调的是谁），整类禁 */
public class BadLookup {
  Object virtual() throws Exception {
    return MethodHandles.lookup().findVirtual(Object.class, "toString", MethodType.methodType(String.class));
  }

  Object stat() throws Exception {
    return MethodHandles.publicLookup().findStatic(String.class, "valueOf", MethodType.methodType(String.class, Object.class));
  }
}
