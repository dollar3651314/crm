package app.crm.admin.auth;

import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.crypto.DocCrypto;
import app.crm.common.crypto.DocKeyCheck;
import app.crm.common.error.BizException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code crm verify-keys}（第 7 批 B7-6 第二次交付；第 8 批 B8-8，技术方案 13.6）：Amos 在服务器终端隐藏输入另存的 CRM_DOC_KEYS（全部版本）和 CRM_DOC_HMAC_KEY，
 * 宿主机脚本经容器里的本机回环交到这里（关卡同 {@link OpsController}：本机来源 + 容器里的随机令牌），只在内存里建一份 {@link DocCrypto}，
 * 逐条核对库里 {@code doc_key_check} 的校验样本（{@link DocKeyCheck#verify}）。
 * <p>底线 1：值不写日志、不写审计、不回给脚本；格式不对只回一句固定的话（{@code DocCrypto} 的解析报错会带原文片段，不能原样回）。
 * 审计一条「核对证件密钥」（高危，经办人"服务器命令·姓名"）：只有各版本结论和通过 / 失败数。
 * 新接口放新类（第 7 批任务书第一页第二节：OpsController 不再加方法）。
 */
@RestController
class KeyOpsController {
  record VerifyReq(String operator, Map<String, String> identity, String docKeys, String hmacKey) {}

  static final String FORMAT_TEXT = "输入的格式不对：CRM_DOC_KEYS 要是 v<版本>:<Base64>（多个版本用逗号隔开，每个 32 字节），CRM_DOC_HMAC_KEY 要是 32 字节的 Base64（值不显示）";

  private final OpsController ops;
  private final Reset2faService reset;
  private final DocKeyCheck check;
  private final Audit audit;

  KeyOpsController(OpsController ops, Reset2faService reset, DocKeyCheck check, Audit audit) {
    this.ops = ops;
    this.reset = reset;
    this.check = check;
    this.audit = audit;
  }

  @PostMapping("/internal/ops/verify-keys")
  Map<String, Object> verify(@RequestBody VerifyReq r, HttpServletRequest req) {
    ops.check(req);
    try {
      Reset2faService.checkOperator(r.operator());
    } catch (BizException e) {
      reset.serverRefused("verify-keys", r.operator(), e.getMessage(), OpsController.identity(r.identity()));
      throw e;
    }
    DocCrypto with;
    try {
      with = new DocCrypto(r.docKeys() == null ? "" : r.docKeys(), 0, r.hmacKey() == null ? "" : r.hmacKey());
    } catch (RuntimeException e) {
      reset.serverRefused("verify-keys", r.operator(), "输入的格式不对（值不记录）", OpsController.identity(r.identity()));
      throw new BizException(400, "KEYS_FORMAT", FORMAT_TEXT);
    }
    List<DocKeyCheck.Result> results = check.verify(with);
    List<Map<String, Object>> rows = new ArrayList<>();
    StringBuilder text = new StringBuilder();
    int passed = 0;
    for (DocKeyCheck.Result x : results) {
      rows.add(Map.of("version", x.version(), "verdict", x.verdict(), "pass", x.pass()));
      if (x.pass()) passed++;
      if (!text.isEmpty()) text.append("；");
      text.append('v').append(x.version()).append(' ').append(x.verdict());
    }
    int failed = results.size() - passed;
    Map<String, Object> extra = new LinkedHashMap<>(OpsController.identity(r.identity()));
    extra.put("command", "verify-keys");
    extra.put("results", text.toString());
    extra.put("passed", passed);
    extra.put("failed", failed);
    audit.write(new Entry(new Actor(Audit.ActorType.SERVER_CMD, null, Reset2faService.serverActorName(r.identity(), r.operator())),
        AdminAuthService.CATEGORY, null, null, "核对证件密钥", null, null, extra, null, null, true));
    return Map.of("results", rows, "passed", passed, "failed", failed);
  }
}
