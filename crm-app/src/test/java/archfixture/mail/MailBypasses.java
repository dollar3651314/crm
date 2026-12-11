package archfixture.mail;

import app.crm.notify.internal.MailOutbox;

/**
 * MailEntryTest（机器检查 M1）的反例：每个嵌套类各用一种写法绕过 TemplateMailer 直接往发件箱写（只在测试代码里，不进生产 jar）。
 * 每一种都要被报出来。
 */
public final class MailBypasses {
  private MailBypasses() {}

  /** 四个字符串参数的函数接口（给方法引用用） */
  public interface Quad {
    void go(String a, String b, String c, String d);
  }

  /** ① 直接调用 */
  public static final class Direct {
    public void send(MailOutbox o) {
      o.enqueueRaw("X", "a@example.test", "s", "b");
    }
  }

  /** ② 方法引用 */
  public static final class MethodRef {
    public Quad ref(MailOutbox o) {
      return o::enqueueRaw;
    }
  }

  /** ③ 包一层：自己存着 MailOutbox、对外给一个"发自定义正文"的方法 */
  public static final class Wrapper {
    private final MailOutbox o;

    public Wrapper(MailOutbox o) {
      this.o = o;
    }

    public void sendCustom(String to, String body) {
      o.enqueueRaw("X", to, "s", body);
    }
  }

  /** ④ 匿名内部类里调 */
  public static final class Anonymous {
    public Runnable job(MailOutbox o) {
      return new Runnable() {
        @Override
        public void run() {
          o.enqueueRaw("X", "a@example.test", "s", "b");
        }
      };
    }
  }

  /** ⑤ lambda 里调 */
  public static final class Lambda {
    public Runnable job(MailOutbox o) {
      return () -> o.enqueueRaw("X", "a@example.test", "s", "b");
    }
  }

  /** 正例：只用 TemplateMailer，不碰 MailOutbox */
  public static final class Fine {
    public void send(app.crm.notify.api.TemplateMailer m) {
      m.send(app.crm.notify.api.TemplateKey.E49_REBOUND, "a@example.test", app.crm.notify.api.MailVars.of());
    }
  }
}
