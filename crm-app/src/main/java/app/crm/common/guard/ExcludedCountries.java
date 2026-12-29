package app.crm.common.guard;

import app.crm.common.param.SystemParams;
import java.util.Locale;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 不接受的国家 / 地区清单（说明书 01 的 R-01-04、02 的 AC-37-05）。
 *
 * <p><b>只有这一处给出清单</b>：注册和 KYC 提交共用（Amos 2026-12-11 裁决第 3 条）。crm-proto-gap#1 第 4 项起清单在后台"设置 › 系统参数"改、
 * 后台的值为准（{@link SystemParams#excludedCountries()}，每次取当次值）；后台还没有这一行时退回变量 {@code CRM_EXCLUDED_COUNTRIES}。
 * 变量默认留空；生产没填由 {@link ProductionGuard} 拒绝启动；测试配置里是规格的占位清单（美国、欧盟 / 欧洲经济区、FATF 高风险）。
 * 写法：ISO 3166-1 两位，逗号、分号或空白分隔，大小写不限。
 */
@Component
public class ExcludedCountries {
  private final SystemParams params;

  @Autowired
  public ExcludedCountries(SystemParams params) {
    this.params = params;
  }

  /** 单元测试用：固定清单，不连库 */
  public ExcludedCountries(String spec) {
    this(SystemParams.fixed(spec, 30));
  }

  public static Set<String> parse(String spec) {
    return SystemParams.parseCountries(spec);
  }

  /** 这个国家 / 地区在不在清单里（传进来的应该已经是大写两位） */
  public boolean contains(String code) {
    return code != null && params.excludedCountries().contains(code.toUpperCase(Locale.ROOT));
  }

  public Set<String> codes() {
    return params.excludedCountries();
  }
}
