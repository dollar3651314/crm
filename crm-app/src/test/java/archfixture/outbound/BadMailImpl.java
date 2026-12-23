package archfixture.outbound;

/** 反例：自己 new JavaMailSenderImpl（绕开演练模式换掉的 Bean） */
public class BadMailImpl {
  Object go() {
    return new org.springframework.mail.javamail.JavaMailSenderImpl();
  }
}
