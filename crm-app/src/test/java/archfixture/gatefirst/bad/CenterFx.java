package archfixture.gatefirst.bad;

import org.springframework.transaction.annotation.Transactional;

/** 照审批中心：先 lock 再 apply，处理器有多个实现 */
class CenterFx {
  Handler handler;

  @Transactional
  public void approve(long login) {
    handler.lock();
    handler.apply(login);
  }
}
