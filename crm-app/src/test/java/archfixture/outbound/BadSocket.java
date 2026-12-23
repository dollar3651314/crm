package archfixture.outbound;

/** 反例 Y3：自己开 Socket（子类也算：子类构造里调了 Socket 的构造、go 里 new 了子类） */
public class BadSocket {
  static class Sub extends java.net.Socket {}

  Object go() {
    return new Sub();
  }
}
