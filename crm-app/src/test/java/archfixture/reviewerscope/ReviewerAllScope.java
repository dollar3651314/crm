package archfixture.reviewerscope;

import app.crm.approval.api.CustomerScope;
import app.crm.approval.api.Reviewer;
import java.util.Set;
import java.util.function.Supplier;

/** {@code app.crm.arch.ReviewerScopeTest} 的反例：两处用不带数据范围的构造（直接 new、构造引用），一处带了范围（不报） */
public final class ReviewerAllScope {
  private ReviewerAllScope() {}

  public static Reviewer bare() {
    return new Reviewer(1, "甲", "a@example.test", false, Set.of(), null, "203.0.113.8");
  }

  public static Supplier<Reviewer> viaLambda() {
    return () -> new Reviewer(2, "乙", "b@example.test", false, Set.of(), null, "203.0.113.8");
  }

  public static Reviewer scoped() {
    return new Reviewer(3, "丙", "c@example.test", false, Set.of(), null, "203.0.113.8", CustomerScope.ALL);
  }
}
