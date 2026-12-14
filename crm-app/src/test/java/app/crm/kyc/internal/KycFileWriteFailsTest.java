package app.crm.kyc.internal;

import app.crm.kyc.KycSamples;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.reset;

import app.crm.common.crypto.DocCrypto;
import app.crm.kyc.api.Kyc;
import app.crm.portal.PortalTestSupport;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * KYC 提交写到第 2 个证件文件时失败（PR #23 联合审查 🟡2）：整笔回滚，<b>已经写好的第 1 个 .enc 也要删掉</b>，目录里不留孤儿。
 * 以前回滚清理在写完全部文件之后才注册，中途抛错时还没注册，第 1 个文件就留下了。
 */
// @MockitoSpyBean 让它另起一套 Spring 上下文：服务器命令令牌文件、证件目录都另用一个，目录里只有这条用例写的文件
@TestPropertySource(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-kyc-write-fails", "crm.kyc.dir=${java.io.tmpdir}/crm-kyc-test-write-fails"})
class KycFileWriteFailsTest extends PortalTestSupport {
  @MockitoSpyBean
  DocCrypto crypto;
  @Autowired
  KycService service;
  @Value("${crm.kyc.dir}")
  String dir;

  @AfterEach
  void restore() {
    reset(crypto);
  }

  List<String> filesInDir() throws Exception {
    Path d = Path.of(dir);
    if (!Files.isDirectory(d)) return List.of();
    try (Stream<Path> s = Files.list(d)) {
      return s.map(p -> p.getFileName().toString()).sorted().toList();
    }
  }

  Kyc.Submit idCard() {
    Map<String, Kyc.Upload> m = new LinkedHashMap<>();
    for (String k : List.of("ID_FRONT", "ID_BACK")) {
      m.put(k, new Kyc.Upload(k, "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 4, 5, 6, (byte) k.length()}));
    }
    return KycSamples.of("ID_CARD", "110101199001014321", "2030-12-31", "1990-01-01", "TH", "TH", m);
  }

  @Test
  @DisplayName("🟡2 第 2 个证件文件写失败：提交报错、整笔回滚（没有认证单），第 1 个已写好的 .enc 也被删掉，目录里一个文件都不留")
  void 第二个文件写失败不留第一个() throws Exception {
    Path d = Path.of(dir);
    Files.createDirectories(d);
    try (Stream<Path> s = Files.list(d)) {
      for (Path p : s.toList()) Files.deleteIfExists(p);
    }
    long id = seedVerifiedCustomer(uniqueEmail("kycfail"), PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    // 第 1 次照常加密写盘，第 2 次抛错（磁盘满、IO 错这一类）
    doCallRealMethod().doThrow(new IllegalStateException("写证件文件失败（测试注入）")).when(crypto).encryptFile(anyLong(), any(), any());
    assertThatThrownBy(() -> service.submit(id, idCard(), PORTAL_IP)).isInstanceOf(IllegalStateException.class).hasMessageContaining("测试注入");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM kyc_application WHERE customer_id = ?", Integer.class, id)).as("整笔回滚").isZero();
    assertThat(filesInDir()).as("第 1 个 .enc 也删掉（以前留成孤儿）").isEmpty();

    // 对照：不注入时同一个客户照常提交，四个文件都在（证明上面"目录是空的"不是因为根本没写；B2 起多了自拍、地址证明）
    reset(crypto);
    long app = service.submit(id, idCard(), PORTAL_IP);
    List<String> keys = jdbc.queryForList("SELECT file_key FROM kyc_doc WHERE application_id = ? ORDER BY id", String.class, app);
    assertThat(keys).hasSize(4);
    assertThat(filesInDir()).containsExactlyInAnyOrderElementsOf(keys);
  }
}
