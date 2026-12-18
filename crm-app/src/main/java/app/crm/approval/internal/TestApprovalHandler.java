package app.crm.approval.internal;

import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalTypeHandler;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.common.guard.NonProductionOnly;
import app.crm.common.guard.ProductionGuard;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 测试审批类型 TEST（第 1 批 D2：真正的审批业务——KYC、出金……——在后面的批次，先用它把审批中心的框架跑通；Amos 12-10 定）。
 * 只在非生产 profile 注册（生产没有这个 Bean，建单直接拒；另有 ApprovalCenter 的生产判断、ProductionGuard 启动检查，三道）。
 * 没有业务单（不锁别的东西），发起人是在后台点"新建测试审批单"的员工；payload {@code {"failOnApprove": true}} 时"原流程"在通过那一刻不过
 * （模拟余额、上限变了，R-16-08）。审它要 SP-01（不另加权限点，Amos 12-10 定）。
 */
@Component
@Profile(ProductionGuard.NON_PROD)
@NonProductionOnly
public class TestApprovalHandler implements ApprovalTypeHandler {
  public static final String TYPE = "TEST";
  private static final JsonMapper JSON = JsonMapper.builder().build();

  @Override
  public String type() {
    return TYPE;
  }

  /** 测试单由员工发起，不涉及客户 */
  @Override
  public java.util.List<Long> involvedCustomers(Approval a) {
    return java.util.List.of();
  }

  /** 测试类型没有自己的通知事件：通过 / 驳回由通知中心给发起的员工发 E-39 站内信 */
  @Override
  public boolean notifiesOwnResult() {
    return false;
  }

  static boolean failOnApprove(String payload) {
    if (payload == null || payload.isBlank()) return false;
    JsonNode n = JSON.readTree(payload);
    return n.path("failOnApprove").asBoolean(false);
  }

  @Override
  public void onApproved(Approval a, Reviewer by, Object subject) {
    if (failOnApprove(a.payloadJson())) throw new BizException(409, "TEST_CHECK_FAILED", "测试类型模拟原流程这一刻的校验不过（例如余额、上限变了）");
  }
}
