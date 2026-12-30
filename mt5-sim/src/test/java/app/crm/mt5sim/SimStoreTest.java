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
    smtp.restore(new SmtpMock.State(7, List.of(new SmtpMock.Mail(7, "crm@x.test", List.of("a@x.test"), "验证码", "123456", "raw", Instant.parse("2026-12-29T08:46:00Z")))));
    topup.restore(new TopUpSim.State(42, Map.of("C1", Map.of("tron", "Taddr")), List.of(),
        List.of(new TopUpSim.Deposit(41, "C1", "tron", "Taddr", "tx1", new BigDecimal("1000.00"), Instant.parse("2026-12-29T08:00:00Z"))),
        List.of(new TopUpSim.Delivery("evt_1", "deposit", 200, "{}")), Map.of(),
        // crm-topup-sim-faults#1：可重放的到账回调原文、暂停服务也落盘
        Map.of("evt_1", Map.of("customer_id", "C1", "amount", "1000.00")), true));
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
    assertThat(smtp2.list("a@x.test")).extracting(SmtpMock.Mail::receivedAt).as("收到时刻（#219 后台模拟邮箱页显示）也落盘").containsExactly(Instant.parse("2026-12-29T08:46:00Z"));
    assertThat(topup2.state().get("customers")).isEqualTo(1);
    assertThat(topup2.state().get("deposits").toString()).contains("C1");
    assertThat(topup2.paused()).as("暂停服务重启后还在，要显式退出").isTrue();
    assertThat(topup2.snapshot().events()).containsOnlyKeys("evt_1");
  }

  @Test
  void 旧的落盘文件没有TopUP重放记录和暂停_照样恢复成没暂停() throws Exception {
    // crm-topup-sim-faults#1 之前写的 state.json 里 topup 没有 events、paused 两项：写一份新格式的再把这两项删掉，当成旧文件读
    TopUpSim topup = newTopUp();
    topup.restore(new TopUpSim.State(7, Map.of("C1", Map.of()), List.of(), List.of(), List.of(), Map.of(), Map.of("evt_9", Map.of("amount", "1.00")), true));
    SimStore store = new SimStore(dir, newSim(), null, topup);
    store.start();
    store.stop();
    String text = Files.readString(dir.resolve(SimStore.FILE));
    String old = text.replaceFirst(",\\s*\"events\"\\s*:\\s*\\{\"evt_9\"\\s*:\\s*\\{\"amount\"\\s*:\\s*\"1\\.00\"\\}\\}", "")
        .replaceFirst(",\\s*\"paused\"\\s*:\\s*true", "");
    assertThat(old).as("两项都删掉了").doesNotContain("evt_9").doesNotContain("\"paused\"");
    Files.writeString(dir.resolve(SimStore.FILE), old);
    TopUpSim topup2 = newTopUp();
    new SimStore(dir, newSim(), null, topup2).start();
    assertThat(topup2.paused()).isFalse();
    assertThat(topup2.snapshot().events()).isEmpty();
    assertThat(topup2.state().get("customers")).as("别的照常恢复").isEqualTo(1);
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

  /**
   * crm-demo-env-review#4 🔴1 复现：丢数据前成交号到了 5、持仓号到了 4；新模拟器从 1 数，补回账号后再成交会重用 crm 已入过的号（crm 静默跳过、不算佣）。
   * 补账号时带上 crm 见过的最大号 → 之后的成交号、持仓号都在它之上；只抬不降；负数拒绝且什么都不改。
   */
  @Test
  void 丢了数据从1数_补账号带crm见过的最大号_新成交号和持仓号都在它之上() {
    Mt5Sim old = newSim();
    old.userAdd(8000007L, "real\\standard", 200, "C7", "", "Main1234", "Inv12345");
    old.balance(8000007L, Model.DEAL_BALANCE, 1000, "DEP", false, "gateway");
    old.demoTrade(8000007L, "EURUSD", 0.1, 5, 0);
    Map<String, Object> second = old.demoTrade(8000007L, "EURUSD", 0.1, 5, 0);
    @SuppressWarnings("unchecked")
    Map<String, Object> closed = (Map<String, Object>) second.get("closed");
    long crmMaxDeal = ((Number) closed.get("dealOut")).longValue();
    long crmMaxPos = ((Number) closed.get("position")).longValue();
    long floor = Math.max(crmMaxDeal, crmMaxPos);

    // 没带 floor：照旧从 1 数（这就是审查探针里撞号的样子）
    Mt5Sim naive = newSim();
    naive.restoreAccounts(List.of(new Mt5Sim.AccountSpec(8000007L, "real\\standard", 200, 1000, 0, "C7")));
    @SuppressWarnings("unchecked")
    long reused = ((Number) ((Map<String, Object>) naive.demoTrade(8000007L, "EURUSD", 0.1, 5, 0).get("closed")).get("dealIn")).longValue();
    assertThat(reused).as("不抬号就会重用 crm 见过的号").isLessThanOrEqualTo(crmMaxDeal);

    Mt5Sim sim = newSim();
    assertThat(sim.countersBehind(floor)).as("新模拟器的号落在 crm 见过的号里").isTrue();
    assertThat(sim.countersBehind(0)).as("0 = 不比").isFalse();
    assertThatThrownBy(() -> sim.restoreAccounts(List.of(new Mt5Sim.AccountSpec(8000007L, "real\\standard", 200, 1000, 0, "C7")), -1))
        .isInstanceOf(Mt5Error.class).hasMessageContaining("dealFloor");
    assertThat(sim.hasLogin(8000007L)).as("拒绝时一个账号都不补").isFalse();
    assertThat(sim.countersBehind(floor)).as("拒绝时号也不动").isTrue();
    Map<String, Object> r = sim.restoreAccounts(List.of(new Mt5Sim.AccountSpec(8000007L, "real\\standard", 200, 1000, 0, "C7")), floor);
    assertThat(r.get("nextDeal")).isEqualTo(floor + 1);
    assertThat(r.get("nextOrder")).isEqualTo(floor + 1);
    assertThat(sim.countersBehind(floor)).isFalse();
    @SuppressWarnings("unchecked")
    Map<String, Object> now = (Map<String, Object>) sim.demoTrade(8000007L, "EURUSD", 0.1, 5, 0).get("closed");
    assertThat(((Number) now.get("dealIn")).longValue()).isGreaterThan(crmMaxDeal);
    assertThat(((Number) now.get("dealOut")).longValue()).isGreaterThan(crmMaxDeal);
    assertThat(((Number) now.get("position")).longValue()).as("持仓号 = 开仓单号，也不撞").isGreaterThan(crmMaxPos);
    long dep = ((Number) sim.balance(8000007L, Model.DEAL_BALANCE, 1, "X", false, "gateway").get("ticket")).longValue();
    assertThat(dep).as("余额成交的号也在上面").isGreaterThan(floor);
    // 只抬不降：再带一个小的 floor、只抬号（空账号列表）
    Map<String, Object> again = sim.restoreAccounts(List.of(), 1);
    assertThat(((Number) again.get("nextDeal")).longValue()).isEqualTo(dep + 1);
    assertThat(again.get("added")).isEqualTo(List.of());

    // 成交号已经在上面、单号（持仓号）还落在里面，也算落后：抬的是两个号
    Mt5Sim half = newSim();
    half.userAdd(8000007L, "real\\standard", 200, "C7", "", "Main1234", "Inv12345");
    half.insertDeal(new Mt5Sim.DealSpec(floor + 10, 8000007L, null, null, null, null, null, null, null, null, null, null, null, null));
    assertThat(half.countersBehind(floor)).as("单号还在 crm 见过的持仓号里 → 下一笔开仓的持仓号会撞").isTrue();
    half.restoreAccounts(List.of(), floor);
    assertThat(half.countersBehind(floor)).isFalse();
    // 反过来：单号已经在上面、成交号还落在里面（正常操作造不出来，用落盘恢复直接给两个号），也算落后
    Mt5Sim low = newSim();
    Mt5Sim.State[] st = new Mt5Sim.State[1];
    low.writeState(x -> st[0] = x);
    Mt5Sim.State s0 = st[0];
    low.restore(new Mt5Sim.State(s0.users(), s0.positions(), s0.deals(), s0.lastPrice(), s0.nextLogin(), 2, floor + 5, s0.maskMode(), s0.batchPaging(),
        s0.delayedEvents(), s0.symbols(), s0.groups()));
    assertThat(low.countersBehind(floor)).as("成交号还在 crm 见过的号里 → 下一笔成交号会撞").isTrue();
    low.restoreAccounts(List.of(), floor);
    assertThat(low.countersBehind(floor)).isFalse();
  }

  @Test
  void 状态文件只有自己能读写_0600_上次留下的宽权限tmp也换掉() throws Exception {
    Mt5Sim sim = newSim();
    Files.writeString(dir.resolve(SimStore.FILE + ".tmp"), "半截");
    Files.setPosixFilePermissions(dir.resolve(SimStore.FILE + ".tmp"), java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
    SimStore store = new SimStore(dir, sim, null, null);
    store.start();
    sim.userAdd(8000001L, "real\\standard", 200, "A", "", "Main1234", "Inv12345");
    store.stop();
    assertThat(java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve(SimStore.FILE)))).isEqualTo("rw-------");
    assertThat(Files.exists(dir.resolve(SimStore.FILE + ".tmp"))).isFalse();
  }
}
