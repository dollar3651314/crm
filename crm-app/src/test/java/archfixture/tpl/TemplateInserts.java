package archfixture.tpl;

import app.crm.notify.internal.TemplateRepo;
import java.time.LocalDateTime;

/**
 * MailEntryTest 里"只有 notify.api.Templates 能调 TemplateRepo.insert"（PR #19 运维安全审查 🟡3）的反例：每个嵌套类一种写法，都要报。
 * 只在测试代码里，不进生产 jar。
 */
public final class TemplateInserts {
  private TemplateInserts() {}

  /** 七个参数的函数接口（给方法引用用） */
  public interface Seven {
    boolean go(String k, String l, int v, String s, String b, long id, LocalDateTime at);
  }

  /** ① 直接调用 */
  public static final class Direct {
    public boolean go(TemplateRepo r) {
      return r.insert("STAFF_INVITE", "zh", 2, "s", "b", 1L, LocalDateTime.now());
    }
  }

  /** ② 方法引用 */
  public static final class MethodRef {
    public Seven go(TemplateRepo r) {
      return r::insert;
    }
  }

  /** ③ 子类里调 super.insert */
  public static final class Sub extends TemplateRepo {
    public Sub() {
      super(null);
    }

    public boolean go() {
      return super.insert("STAFF_INVITE", "zh", 2, "s", "b", 1L, LocalDateTime.now());
    }
  }

  /** 正例：只读 */
  public static final class Read {
    public int go(TemplateRepo r) {
      return r.allCurrent().size();
    }
  }
}
