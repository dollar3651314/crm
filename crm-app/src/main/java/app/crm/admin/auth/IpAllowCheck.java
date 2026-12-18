package app.crm.admin.auth;

import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 启动时整表校验后台 IP 白名单（PR #8 运维安全 🟡5）：有一行格式不对就拒绝启动，写明是第几行、哪个 id、写的是什么，
 * 而不是等运行时整张表解析失败把所有人都拒掉。运行中被人改坏的行由登录时跳过并记 ERROR（{@link AdminAuthService#ipAllowed}）。
 * 第 1 批 C 的白名单管理页入库前也按同样的规则校验。
 */
@Component
class IpAllowCheck implements ApplicationRunner {
  private final StaffAuthRepo repo;

  IpAllowCheck(StaffAuthRepo repo) {
    this.repo = repo;
  }

  @Override
  public void run(ApplicationArguments args) {
    List<String> bad = problems(repo.ipAllow());
    if (!bad.isEmpty()) throw new IllegalStateException("后台 IP 白名单有格式不对的行，拒绝启动：" + String.join("；", bad));
  }

  /** 白名单的一行：必须正好是一个 IP 或网段（一行写几个、写错都算坏行） */
  static java.util.Optional<IpRanges> parseRow(String cidr) {
    if (cidr == null || cidr.isBlank() || cidr.strip().split("[,，\\s]+").length != 1) return java.util.Optional.empty();
    return IpRanges.parse(cidr).filter(r -> !r.isEmpty());
  }

  static List<String> problems(List<StaffAuthRepo.IpRow> rows) {
    List<String> out = new ArrayList<>();
    for (int i = 0; i < rows.size(); i++) {
      StaffAuthRepo.IpRow r = rows.get(i);
      if (parseRow(r.cidr()).isEmpty()) {
        out.add("第 " + (i + 1) + " 行（id=" + r.id() + "）\"" + r.cidr() + "\" 不是一个 IP 或网段");
      }
    }
    return out;
  }
}
