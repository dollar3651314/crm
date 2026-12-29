package app.crm.mt5sim;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 模拟器状态落盘（crm-demo-env#5）：重启后账号、余额、持仓、成交、品种和组、假邮件、TopUP 记录都还在；文件坏了拒绝启动、不清空；
 * 原子写（不留 .tmp）、没改不写；按 crm 镜像补账号只补没有的。
 */
class SimStoreTest {
  @TempDir
  Path dir;

  static final SimProperties PROPS = new SimProperties(100001, "NY_PLUS_7", List.of("real\\standard"), Map.of("EURUSD", 100000.0, "XAUUSD", 100.0), 1000, true, null);

  static Mt5Sim newSim() {
    ServerClock clock = new ServerClock(PROPS);
    return new Mt5Sim(PROPS, clock, new EventHub(clock, new Faults(), PROPS));
  }

  static TopUpSim newTopUp() {
    return new TopUpSim(0, "127.0.0.1", "", "", "", 0);
  }

  @Test
  void 重启后全部还在() throws Exception {
    Mt5Sim sim = newSim();
    SmtpMock smtp = new SmtpMock(0, "127.0.0.1");
    TopUpSim topup = newTopUp();
    SimStore store = new SimStore(dir, sim, smtp, topup);
    store.start();

    long login = ((Number) sim.userAdd(8000001L, "real\\standard", 200, "Anan", "a@x.test", "Main1234", "Inv12345").get("Login")).longValue();
    sim.balance(login, Model.DEAL_BALANCE, 3086.5, "DEP1", false, "gateway");
    long pos = ((Number) sim.open(login, "EURUSD", "buy", 0.3, 1.085).get("PositionID")).longValue();
    sim.close(pos, null, 1.0872);
    sim.open(login, "XAUUSD", "sell", 0.05, 2350.0);
    sim.putSymbol("GBPJPY", null, 100000.0, null, 3, "JPY");
    sim.addGroup("real\\vip", null);
    sim.setGroupSymbol("real\\vip", "EURUSD", 5, 1.5);
    smtp.restore(new SmtpMock.State(7, List.of(new SmtpMock.Mail(7, "crm@x.test", List.of("a@x.test"), "验证码", "123456", "raw"))));
    topup.restore(new TopUpSim.State(42, Map.of("C1", Map.of("tron", "Taddr")), List.of(),
        List.of(new TopUpSim.Deposit(41, "C1", "tron", "Taddr", "tx1", new BigDecimal("1000.00"), Instant.parse("2026-12-29T08:00:00Z"))),
        List.of(new TopUpSim.Delivery("evt_1", "deposit", 200, "{}")), Map.of()));
    Map<String, Object> account = sim.account(login);
    List<Map<String, Object>> deals = sim.deals(login, 0, Long.MAX_VALUE / 2);
    store.stop(); // 关机时写一次
    assertThat(Files.exists(dir.resolve(SimStore.FILE))).isTrue();
    assertThat(Files.exists(dir.resolve(SimStore.FILE + ".tmp"))).as("原子改名后不留 .tmp").isFalse();

    Mt5Sim sim2 = newSim();
    SmtpMock smtp2 = new SmtpMock(0, "127.0.0.1");
    TopUpSim topup2 = newTopUp();
    new SimStore(dir, sim2, smtp2, topup2).start();
    assertThat(sim2.account(login)).isEqualTo(account);
    assertThat(sim2.deals(login, 0, Long.MAX_VALUE / 2)).isEqualTo(deals);
    assertThat(sim2.positions(login)).hasSize(1);
    assertThat(sim2.checkPassword(login, "main", "Main1234")).as("密码哈希也在").isTrue();
    assertThat(sim2.hasSymbol("GBPJPY")).isTrue();
    assertThat(sim2.groupGet("real\\vip").toString()).contains("CommAgent=1.5");
    // 计数接着往下：新开户、新成交不撞号
    long next = ((Number) sim2.userAdd(null, "real\\standard", 100, "N", "", "Main1234", "Inv12345").get("Login")).longValue();
    assertThat(next).isEqualTo(100001);
    long newDeal = ((Number) sim2.balance(login, Model.DEAL_BALANCE, 1, "X", false, "gateway").get("ticket")).longValue();
    assertThat(newDeal).isGreaterThan(deals.stream().mapToLong(d -> ((Number) d.get("Deal")).longValue()).max().orElseThrow());
    assertThat(smtp2.list("a@x.test")).extracting(SmtpMock.Mail::text).containsExactly("123456");
    assertThat(topup2.state().get("customers")).isEqualTo(1);
    assertThat(topup2.state().get("deposits").toString()).contains("C1");
  }

  @Test
  void 十万笔成交_流式写读得回() throws Exception {
    // /sim/deals/bulk 一次最多 10 万笔；写盘是持锁流式写、读回直接反序列化成成交对象，不另外复制一份（容器里堆只有 56 MB）
    Mt5Sim sim = newSim();
    sim.userAdd(8000001L, "real\\standard", 100, "A", "", "Main1234", "Inv12345");
    sim.insertDeals(8000001L, 100_000, "EURUSD", null);
    SimStore store = new SimStore(dir, sim, null, null);
    store.start();
    store.stop();
    sim = null;
    store = null;
    Mt5Sim sim2 = newSim();
    new SimStore(dir, sim2, null, null).start();
    int[] n = new int[1];
    sim2.writeState(st -> n[0] = st.deals().size());
    assertThat(n[0]).isEqualTo(100_000);
  }

  @Test
  void 没改不写_改了才写() throws Exception {
    Mt5Sim sim = newSim();
    SimStore store = new SimStore(dir, sim, null, null);
    store.start();
    sim.userAdd(8000001L, "real\\standard", 100, "A", "", "Main1234", "Inv12345");
    store.saveIfChanged();
    Path f = dir.resolve(SimStore.FILE);
    long t0 = Files.getLastModifiedTime(f).toMillis();
    Files.setLastModifiedTime(f, java.nio.file.attribute.FileTime.fromMillis(t0 - 60_000));
    store.saveIfChanged();
    assertThat(Files.getLastModifiedTime(f).toMillis()).as("没改不重写").isEqualTo(t0 - 60_000);
    sim.setPrice("EURUSD", 1.1);
    store.saveIfChanged();
    assertThat(Files.getLastModifiedTime(f).toMillis()).isGreaterThan(t0 - 60_000);
  }

  @Test
  void 文件坏了拒绝启动_不清空_写明怎么处理() throws Exception {
    for (String bad : new String[] {"{\"version\":1,\"mt5\":{\"users\":[", "", "{\"version\":2,\"mt5\":{}}", "{\"version\":1}",
        "{\"version\":1,\"mt5\":{\"users\":[],\"positions\":[],\"deals\":[]}}"}) {
      Files.writeString(dir.resolve(SimStore.FILE), bad);
      Mt5Sim sim = newSim();
      sim.userAdd(8000001L, "real\\standard", 100, "A", "", "Main1234", "Inv12345");
      assertThatThrownBy(() -> new SimStore(dir, sim, null, null).start()).as(bad).isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("拒绝启动（不会自动清空）").hasMessageContaining(dir.resolve(SimStore.FILE).toString()).hasMessageContaining("crm sim-restore");
      assertThat(Files.readString(dir.resolve(SimStore.FILE))).as("坏文件原样留着").isEqualTo(bad);
    }
  }

  @Test
  void 写到一半出错_正式文件还是上一份完整的_能读回() throws Exception {
    Mt5Sim sim = newSim();
    boolean[] boom = new boolean[1];
    TopUpSim topup = new TopUpSim(0, "127.0.0.1", "", "", "", 0) {
      @Override
      State snapshot() {
        if (boom[0]) throw new IllegalStateException("模拟写到一半崩了");
        return super.snapshot();
      }
    };
    SimStore store = new SimStore(dir, sim, null, topup);
    store.start();
    sim.userAdd(8000001L, "real\\standard", 100, "A", "", "Main1234", "Inv12345");
    store.saveIfChanged();
    String good = Files.readString(dir.resolve(SimStore.FILE));
    // 再改、写的时候 MT5 那块已经写进去了、TopUP 那块出错：正式文件不动
    sim.userAdd(8000002L, "real\\standard", 100, "B", "", "Main1234", "Inv12345");
    boom[0] = true;
    store.saveIfChanged();
    assertThat(Files.readString(dir.resolve(SimStore.FILE))).isEqualTo(good);
    Mt5Sim sim2 = newSim();
    new SimStore(dir, sim2, null, null).start();
    assertThat(sim2.hasLogin(8000001L)).isTrue();
    assertThat(sim2.hasLogin(8000002L)).isFalse();
    // 好了以后下一轮补写（写失败不记成"已写"）
    boom[0] = false;
    store.saveIfChanged();
    Mt5Sim sim3 = newSim();
    new SimStore(dir, sim3, null, null).start();
    assertThat(sim3.hasLogin(8000002L)).isTrue();
  }

  @Test
  void 版本不认识_内容再对也拒绝启动() throws Exception {
    Mt5Sim sim = newSim();
    sim.userAdd(8000001L, "real\\standard", 100, "A", "", "Main1234", "Inv12345");
    SimStore store = new SimStore(dir, sim, null, null);
    store.start();
    store.stop();
    Path f = dir.resolve(SimStore.FILE);
    String v2 = Files.readString(f).replaceFirst("\"version\":1", "\"version\":2");
    assertThat(v2).contains("\"version\":2");
    Files.writeString(f, v2);
    assertThatThrownBy(() -> new SimStore(dir, newSim(), null, null).start()).isInstanceOf(IllegalStateException.class).hasMessageContaining("版本不认识：2");
    assertThat(Files.readString(f)).isEqualTo(v2);
  }

  @Test
  void 不填目录就不落盘() throws Exception {
    SimStore store = new SimStore((Path) null, newSim(), null, null);
    store.start();
    store.stop();
    assertThat(store.enabled()).isFalse();
    try (var s = Files.list(dir)) {
      assertThat(s.count()).isZero();
    }
  }

  @Test
  void 按crm镜像补账号_只补没有的_组没有先建_不造成交() {
    Mt5Sim sim = newSim();
    sim.userAdd(8000009L, "real\\standard", 100, "new", "", "Main1234", "Inv12345");
    sim.balance(8000009L, Model.DEAL_BALANCE, 50, "DEP", false, "gateway");
    Map<String, Object> r = sim.restoreAccounts(List.of(new Mt5Sim.AccountSpec(8000007L, "real\\standard", 200, 3086.5, 0, "C7"),
        new Mt5Sim.AccountSpec(8000008L, "real\\old", 500, 101, 10, "C8"), new Mt5Sim.AccountSpec(8000009L, "real\\standard", 100, 999, 0, "C9")));
    assertThat(r.get("added")).isEqualTo(List.of(8000007L, 8000008L));
    assertThat(r.get("skipped")).isEqualTo(List.of(8000009L));
    assertThat(sim.balanceOf(8000007L)).isEqualTo(3086.5);
    assertThat(sim.balanceOf(8000008L)).isEqualTo(101.0);
    assertThat(sim.account(8000008L).get("Credit")).isEqualTo(10.0);
    assertThat(sim.balanceOf(8000009L)).as("已经在的不动").isEqualTo(50.0);
    assertThat(sim.userGet(8000008L).get("Group")).isEqualTo("real\\old");
    assertThat(sim.groups()).contains("real\\old");
    assertThat(sim.deals(8000007L, 0, Long.MAX_VALUE / 2)).as("不造入金成交").isEmpty();
    assertThat(sim.missingLogins(List.of(8000007L, 8000008L, 8000009L, 8000010L))).containsExactly(8000010L);
    long next = ((Number) sim.userAdd(null, "real\\standard", 100, "N", "", "Main1234", "Inv12345").get("Login")).longValue();
    assertThat(next).as("模拟器自己分配的号跳过补回来的").isEqualTo(8000010L);
    // 有一个不对就一个都不补
    assertThatThrownBy(() -> sim.restoreAccounts(List.of(new Mt5Sim.AccountSpec(8000020L, "real\\standard", 100, 1, 0, ""),
        new Mt5Sim.AccountSpec(8000021L, "real\\standard", 0, 1, 0, "")))).isInstanceOf(Mt5Error.class).hasMessageContaining("8000021");
    assertThat(sim.hasLogin(8000020L)).isFalse();
  }
}
