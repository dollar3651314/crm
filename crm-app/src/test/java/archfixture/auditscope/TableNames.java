package archfixture.auditscope;

/** 反例 ⑥ 用的常量（只在测试代码里） */
public final class TableNames {
  private TableNames() {}

  public static final String AUDIT = "audit_log";
}
