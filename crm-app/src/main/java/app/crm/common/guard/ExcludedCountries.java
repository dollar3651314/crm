package app.crm.common.guard;

import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 不接受的国家 / 地区清单（说明书 01 的 R-01-04、02 的 AC-37-05）。
 *
 * <p><b>只有这一处解析</b>：注册和 KYC 提交共用（Amos 2026-12-11 裁决第 3 条）。变量 {@code CRM_EXCLUDED_COUNTRIES} 默认留空；
 * 生产没填由 {@link ProductionGuard} 拒绝启动；测试配置里是规格的占位清单（美国、欧盟 / 欧洲经济区、FATF 高风险）。
 * 写法：ISO 3166-1 两位，逗号、分号或空白分隔，大小写不限。
 */
@Component
public class ExcludedCountries {
  private final Set<String> codes;

  public ExcludedCountries(@Value("${crm.registration.excluded-countries:}") String spec) {
    this.codes = parse(spec);
  }

  public static Set<String> parse(String spec) {
    if (spec == null || spec.isBlank()) return Set.of();
    return Arrays.stream(spec.split("[,;\\s]+")).map(s -> s.strip().toUpperCase(Locale.ROOT)).filter(s -> !s.isEmpty()).collect(Collectors.toUnmodifiableSet());
  }

  /** 这个国家 / 地区在不在清单里（传进来的应该已经是大写两位） */
  public boolean contains(String code) {
    return code != null && codes.contains(code.toUpperCase(Locale.ROOT));
  }

  public Set<String> codes() {
    return codes;
  }
}
