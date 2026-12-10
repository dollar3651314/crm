package app.crm.admin.auth;

import app.crm.common.error.BizException;
import java.util.Map;

/**
 * 高危操作的"原因"：必填，最多 {@link #MAX} 个字（审计表 {@code audit_log.reason} 是 VARCHAR(500)，按字符算）。
 * 前端输入框是同一个上限（web/admin/src/config/limits.ts 的 REASON_MAX，C108 前后端同一上限；limits.test.tsx 核对两边一致，RoleAdminTest 核对和审计表 reason 列一致）。
 * 以前没有上限：超过 500 字写审计时数据库报错，整个回滚、回 500（PR #12 运维安全审查 🟢4）。
 */
final class Reasons {
  static final int MAX = 500;

  private Reasons() {}

  /** 原因为空 → 400 REASON_REQUIRED（提示用 requiredMessage）；去掉首尾空白后超过 MAX 个字 → 400 REASON_TOO_LONG */
  static void check(String reason, String requiredMessage) {
    if (reason == null || reason.isBlank()) throw new BizException(400, "REASON_REQUIRED", requiredMessage);
    String r = reason.strip();
    if (r.codePointCount(0, r.length()) > MAX) {
      throw new BizException(400, "REASON_TOO_LONG", "原因最多 " + MAX + " 个字", Map.<String, Object>of("max", MAX));
    }
  }
}
