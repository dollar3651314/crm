package archfixture.outbound;

/** 反例 N2（#160 复审）：SocketChannel.open / AsynchronousSocketChannel.open */
public class BadChannel {
  Object go() throws Exception {
    return java.nio.channels.SocketChannel.open();
  }

  Object goAsync() throws Exception {
    return java.nio.channels.AsynchronousSocketChannel.open();
  }
}
