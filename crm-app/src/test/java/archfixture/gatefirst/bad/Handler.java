package archfixture.gatefirst.bad;

/** 两个实现：一个 lock 里拿闸门，一个不拿（照审批中心对每个处理器各走一遍） */
interface Handler {
  void lock();

  void apply(long login);
}
