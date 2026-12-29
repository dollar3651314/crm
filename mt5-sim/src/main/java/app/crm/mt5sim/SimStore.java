package app.crm.mt5sim;

import com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility;
import com.fasterxml.jackson.annotation.PropertyAccessor;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.json.JsonMapper;

/**
 * 模拟器状态落盘（crm-demo-env#5）：测试服每次换版本 mt5-sim 都会重启，以前 MT5 账号、余额、持仓、成交、假邮箱、TopUP 记录全在内存里，一重启就和 crm 对不上。
 * <p>{@code mt5-sim.state-dir}（环境变量 {@code MT5_SIM_STATE_DIR}）不填 = 不落盘（默认；单元测试、本机开发照旧）。测试编排 deploy/compose.yml 给 {@code /data}，
 * 挂命名卷 {@code crm-mt5-sim}；生产编排里没有 mt5-sim，也就没有这个卷。
 * <ul>
 * <li>启动时读 {@code state.json}：没有 = 第一次起，从空开始；<b>读不懂（坏了、缺项、版本不认识）就拒绝启动</b>，日志写明文件在哪、怎么处理，不静默清空。</li>
 * <li>每秒看一次三处的修改计数，变了才写；关机（docker stop 发 SIGTERM）时再写一次。</li>
 * <li>原子写：先写同目录的 {@code state.json.tmp}、刷到盘（fsync），再原子改名替换，最后刷目录；写到一半崩了，留下的要么是旧的完整文件、要么是新的完整文件。</li>
 * <li>写失败只记 ERROR、下一秒再试，不影响接口。</li>
 * </ul>
 * 不存的：晚 N 秒才推的事件、注入的异常、拨过的时钟（测试用的临时设置）。
 */
@Component
public class SimStore {
  private static final Logger log = LoggerFactory.getLogger(SimStore.class);
  static final int VERSION = 1;
  static final String FILE = "state.json";

  /** 文件的样子：版本 + 三块（没开的组件那块是 null） */
  record StateFile(int version, Mt5Sim.State mt5, SmtpMock.State smtp, TopUpSim.State topup) {}

  /** Model / Catalog 里是包内字段、没有 getter：按字段读写 */
  static final JsonMapper JSON = JsonMapper.builder()
      .changeDefaultVisibility(v -> v.withVisibility(PropertyAccessor.FIELD, Visibility.ANY).withVisibility(PropertyAccessor.GETTER, Visibility.NONE)
          .withVisibility(PropertyAccessor.IS_GETTER, Visibility.NONE))
      .build();

  private final Path dir;
  private final Mt5Sim sim;
  private final SmtpMock smtp;
  private final TopUpSim topup;
  private ScheduledExecutorService timer;
  private String lastWritten = "";

  @org.springframework.beans.factory.annotation.Autowired
  public SimStore(@Value("${mt5-sim.state-dir:}") String dir, Mt5Sim sim, ObjectProvider<SmtpMock> smtp, ObjectProvider<TopUpSim> topup) {
    this(dir == null || dir.isBlank() ? null : Path.of(dir.strip()), sim, smtp.getIfAvailable(), topup.getIfAvailable());
  }

  /** 测试直接给（smtp、topup 可以是 null） */
  SimStore(Path dir, Mt5Sim sim, SmtpMock smtp, TopUpSim topup) {
    this.dir = dir;
    this.sim = sim;
    this.smtp = smtp;
    this.topup = topup;
  }

  public boolean enabled() {
    return dir != null;
  }

  Path file() {
    return dir.resolve(FILE);
  }

  @PostConstruct
  void start() throws IOException {
    if (dir == null) return;
    Files.createDirectories(dir);
    Path f = file();
    if (Files.exists(f)) {
      load(f);
      lastWritten = fingerprint(); // 刚读回来的，不用马上再写
    } else {
      log.info("模拟器状态落盘：{} 还没有（第一次起），从现在的样子开始", f);
      lastWritten = ""; // 第一轮就写一份（起来之前已经有的改动也算）
    }
    timer = Executors.newSingleThreadScheduledExecutor(r -> {
      Thread t = new Thread(r, "sim-store");
      t.setDaemon(true);
      return t;
    });
    timer.scheduleWithFixedDelay(this::saveIfChanged, 1, 1, TimeUnit.SECONDS);
  }

  @PreDestroy
  void stop() {
    if (timer == null) return;
    timer.shutdownNow();
    try {
      timer.awaitTermination(5, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    saveIfChanged();
  }

  private void load(Path f) {
    StateFile s;
    try {
      s = JSON.readValue(f.toFile(), StateFile.class);
      if (s == null || s.version() != VERSION) throw new IllegalStateException("版本不认识：" + (s == null ? "空文件" : s.version()) + "（只认 " + VERSION + "）");
      if (s.mt5() == null) throw new IllegalStateException("缺少 mt5");
      sim.restore(s.mt5());
      if (smtp != null && s.smtp() != null) smtp.restore(s.smtp());
      if (topup != null && s.topup() != null) topup.restore(s.topup());
    } catch (RuntimeException e) {
      throw new IllegalStateException("模拟器状态文件读不懂，拒绝启动（不会自动清空）：" + f + "：" + e.getMessage()
          + "。处理：先把它挪走留底（例如 mv state.json state.json.bad-日期），再重启 mt5-sim 从空开始，然后执行 sudo crm sim-restore 按 crm 的镜像补回账号", e);
    }
    log.info("模拟器状态从 {} 恢复：账号 {} 个、持仓 {} 笔、成交 {} 笔{}{}", f, s.mt5().users().size(), s.mt5().positions().size(), s.mt5().deals().size(),
        s.smtp() == null ? "" : "、假邮件 " + s.smtp().mails().size() + " 封", s.topup() == null ? "" : "、TopUP 到账 " + s.topup().deposits().size() + " 笔");
  }

  private String fingerprint() {
    return sim.mod() + "/" + (smtp == null ? "-" : smtp.mod()) + "/" + (topup == null ? "-" : topup.mod());
  }

  /** 改过才写（定时器每秒、关机时各调一次）；同一时刻只有一个在写 */
  synchronized void saveIfChanged() {
    String fp = fingerprint();
    if (fp.equals(lastWritten)) return;
    try {
      write();
      lastWritten = fp;
    } catch (IOException | RuntimeException e) {
      log.error("模拟器状态落盘失败（下一秒再试）：{}：{}", file(), e.toString());
    }
  }

  /** 新建文件、权限 0600；文件系统不认 POSIX 权限（非 Linux）时照常建 */
  private static FileChannel open600(Path p) throws IOException {
    java.util.Set<StandardOpenOption> opts = java.util.EnumSet.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    try {
      return FileChannel.open(p, opts, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
    } catch (UnsupportedOperationException e) {
      return FileChannel.open(p, opts);
    }
  }

  /** 原子写：tmp → fsync → 原子改名 → 刷目录 */
  void write() throws IOException {
    Path tmp = dir.resolve(FILE + ".tmp");
    // 只给模拟器自己读写（0600，crm-demo-env-review#4 🟡1：里面有演示客户的名字、邮件内容）：先删掉上次可能留下的 tmp，新建时就带权限（改名后正式文件也是 0600）
    Files.deleteIfExists(tmp);
    try (FileChannel ch = open600(tmp)) {
      // 关生成器时不能连带关掉通道（后面还要 fsync）
      OutputStream out = new java.io.FilterOutputStream(new java.io.BufferedOutputStream(Channels.newOutputStream(ch), 1 << 16)) {
        @Override
        public void write(byte[] b, int off, int len) throws IOException {
          this.out.write(b, off, len);
        }

        @Override
        public void close() throws IOException {
          flush();
        }
      };
      try (JsonGenerator g = JSON.createGenerator(out)) {
        g.writeStartObject();
        g.writeNumberProperty("version", VERSION);
        g.writeName("mt5");
        sim.writeState(s -> JSON.writeValue(g, s));
        g.writeName("smtp");
        JSON.writeValue(g, smtp == null ? null : smtp.snapshot());
        g.writeName("topup");
        JSON.writeValue(g, topup == null ? null : topup.snapshot());
        g.writeEndObject();
      }
      ch.force(true);
    }
    try {
      Files.move(tmp, file(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (AtomicMoveNotSupportedException e) {
      throw new IOException("这个目录不支持原子改名，不写（免得写坏）：" + dir, e);
    }
    try (FileChannel d = FileChannel.open(dir, StandardOpenOption.READ)) {
      d.force(true);
    } catch (IOException e) {
      // 有的文件系统不让打开目录刷盘：改名已经完成，只是断电时可能回到旧文件
      log.debug("刷目录失败：{}", e.toString());
    }
  }
}
