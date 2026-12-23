package app.crm.monitor.internal;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.common.outbound.OutboundGate.Channel;
import app.crm.common.outbound.RecordOnlyOutbound;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** 第 7 批 B7-6：演练模式下外部心跳只记录、不发出（记录里不写网址：网址按密钥对待）；不接闸门时照常发（对照） */
class HeartbeatVerifyOnlyTest {
  @Test
  void 演练模式不发心跳() throws Exception {
    AtomicInteger hits = new AtomicInteger();
    HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    s.createContext("/", ex -> {
      hits.incrementAndGet();
      ex.sendResponseHeaders(204, -1);
      ex.close();
    });
    s.start();
    try {
      String url = "http://127.0.0.1:" + s.getAddress().getPort() + "/hb/secret-path";
      HeartbeatClient c = new HeartbeatClient(url);
      RecordOnlyOutbound rec = new RecordOnlyOutbound();
      c.setOutboundGate(rec);
      assertThat(c.ping()).isEqualTo("演练模式只记录、不发出");
      assertThat(hits.get()).isZero();
      assertThat(rec.attempts()).singleElement().satisfies(a -> assertThat(a.channel()).isEqualTo(Channel.HEARTBEAT));
      assertThat(rec.attempts().toString()).doesNotContain("secret-path");
      assertThat(new HeartbeatClient(url).ping()).isNull();
      assertThat(hits.get()).isEqualTo(1);
    } finally {
      s.stop(0);
    }
  }
}
