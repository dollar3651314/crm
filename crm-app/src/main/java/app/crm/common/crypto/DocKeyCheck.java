package app.crm.common.crypto;

import app.crm.common.crypto.DocCrypto.KeyCheck;
import app.crm.common.guard.ProductionGuard;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 证件密钥自检（第 7 批 B7-6；技术方案 13.6"证件密钥用已知答案校验，不解开真实证件"）：每个密钥版本在 {@code doc_key_check} 里存一条
 * 不含客户信息的校验样本（这个版本加密的固定串 + 用 {@code CRM_DOC_HMAC_KEY} 算的 HMAC）。crm-app 启动时：
 * <ol>
 *   <li>平时：给配置里有、表里还没有样本的版本补一条（{@code INSERT IGNORE}，两个实例同时补只留一条）；</li>
 *   <li>逐条样本校验：解开、比明文、比 HMAC → 每个版本"通过 / 失败（原因）"各一行日志（{@code 证件密钥自检 v<版本>：…}），再一行合计；</li>
 *   <li>演练模式（{@code verify} profile，{@code crm restore --verify-only}）不补样本：恢复出来的库里有哪些样本就校验哪些，配置里有、样本里没有的报"没有样本"。
 *       {@code crm restore --verify-only} 启动后把这几行日志原样打出来，就是演练记录里"各密钥版本结果"。</li>
 * </ol>
 * 日志、输出只有版本号和结论，不写密钥、样本、明文（底线 1）。
 * <p>失败时（Amos 12-23 定）：记 ERROR 日志 + 每个失败的版本发一个 {@link DocKeyCheckFailed} 事件，运行监控（{@code monitor/internal/DocKeyAlert}）
 * 收到后发一条高级提醒（同一版本同一原因待处理时只一条，重启不重复轰炸；演练模式只记录不发）；<b>不挡启动、不暂停上传</b>。
 */
@Component
public class DocKeyCheck implements ApplicationRunner {
  private static final Logger log = LoggerFactory.getLogger(DocKeyCheck.class);
  /** 日志行的开头（deploy/crm 的 restore --verify-only 按它取结果，改了两边一起改） */
  public static final String PREFIX = "证件密钥自检";

  private final DocCrypto crypto;
  private final JdbcTemplate jdbc;
  private final Clock clock;
  private final boolean verify;
  private final ApplicationEventPublisher events;

  public DocKeyCheck(DocCrypto crypto, JdbcTemplate jdbc, Clock clock, Environment env, ApplicationEventPublisher events) {
    this.events = events;
    this.crypto = crypto;
    this.jdbc = jdbc;
    this.clock = clock;
    this.verify = env.acceptsProfiles(Profiles.of(ProductionGuard.VERIFY));
  }

  /** 一个版本的结果；reason 是原因的代号（PASS、NO_KEY、DECRYPT_FAILED、HMAC_MISMATCH、NO_SAMPLE），提醒按"版本 + 代号"去重 */
  public record Result(int version, String verdict, boolean pass, String reason) {}

  /** 自检有一个版本失败（同步事件，在 {@link #check} 里逐个发；只带版本号、代号、结论，不带密钥和样本） */
  public record DocKeyCheckFailed(int version, String reason, String verdict) {}

  @Override
  public void run(ApplicationArguments args) {
    check(crypto, !verify);
  }

  /**
   * {@code crm verify-keys}（第 7 批 B7-6 第二次交付，技术方案 13.6）：用操作人在服务器终端隐藏输入的另存密钥（只在内存里的 {@code with}）
   * 逐条核对库里的校验样本——不补样本、不发提醒（输错一次不是系统故障），只记一行合计日志（只有版本数和通过 / 失败数）。
   * 库里有样本、输入里没有这个版本的算失败（NO_KEY）；输入里有、库里没有样本的算失败（NO_SAMPLE）。
   */
  public List<Result> verify(DocCrypto with) {
    List<Result> out = results(with, false);
    long failed = out.stream().filter(r -> !r.pass()).count();
    log.info("{}（crm verify-keys）：共 {} 个版本，通过 {}、失败 {}", PREFIX, out.size(), out.size() - failed, failed);
    return out;
  }

  /** 补样本（seedMissing 为真时）+ 逐版本校验 + 打日志；返回每个版本的结果（按版本号） */
  public List<Result> check(DocCrypto with, boolean seedMissing) {
    List<Result> out = results(with, seedMissing);
    long failed = out.stream().filter(r -> !r.pass()).count();
    for (Result r : out) {
      if (r.pass()) log.info("{} v{}：{}", PREFIX, r.version(), r.verdict());
      else log.error("{} v{}：{}", PREFIX, r.version(), r.verdict());
    }
    String sum = PREFIX + "：共 " + out.size() + " 个版本，通过 " + (out.size() - failed) + "、失败 " + failed;
    if (failed > 0) log.error(sum);
    else log.info(sum);
    for (Result r : out) {
      if (r.pass()) continue;
      try {
        events.publishEvent(new DocKeyCheckFailed(r.version(), r.reason(), r.verdict()));
      } catch (RuntimeException e) {
        // 提醒发不出去也不挡启动（只记类名，不带消息里可能有的东西）
        log.error("{} v{}：提醒没发出去（{}）", PREFIX, r.version(), e.getClass().getSimpleName());
      }
    }
    return out;
  }

  private List<Result> results(DocCrypto with, boolean seedMissing) {
    Map<Integer, Object[]> rows = new LinkedHashMap<>();
    jdbc.query("SELECT key_version, sample_enc, sample_hmac FROM doc_key_check ORDER BY key_version",
        rs -> {
          rows.put(rs.getInt(1), new Object[] {rs.getBytes(2), rs.getString(3)});
        });
    List<Result> out = new ArrayList<>();
    java.util.SortedSet<Integer> all = new java.util.TreeSet<>(rows.keySet());
    all.addAll(with.versions());
    for (int v : all) {
      Object[] row = rows.get(v);
      if (row == null) {
        if (!seedMissing) {
          out.add(new Result(v, "失败（库里没有这个版本的校验样本）", false, "NO_SAMPLE"));
          continue;
        }
        jdbc.update("INSERT IGNORE INTO doc_key_check (key_version, sample_enc, sample_hmac, created_at_utc) VALUES (?, ?, ?, ?)",
            v, with.encryptCheckSample(v), with.checkSampleHmac(v), app.crm.common.time.ClockConfig.utc(clock));
        row = jdbc.queryForObject("SELECT sample_enc, sample_hmac FROM doc_key_check WHERE key_version = ?",
            (rs, i) -> new Object[] {rs.getBytes(1), rs.getString(2)}, v);
      }
      KeyCheck k = with.checkSample(v, (byte[]) row[0], (String) row[1]);
      out.add(new Result(v, switch (k) {
        case PASS -> "通过";
        case NO_KEY -> "失败（CRM_DOC_KEYS 里没有这个版本）";
        case DECRYPT_FAILED -> "失败（解不开校验样本：这个版本的密钥不对）";
        case HMAC_MISMATCH -> "失败（HMAC 对不上：CRM_DOC_HMAC_KEY 不对）";
      }, k == KeyCheck.PASS, k.name()));
    }
    return out;
  }
}
