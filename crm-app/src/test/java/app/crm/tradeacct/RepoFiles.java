package app.crm.tradeacct;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 用例要对照的仓库文件（不起 Spring 上下文，单独放一个类：起上下文的测试类里不出现读文件调用，见 OpsTokenFileIsolationTest）。
 * 工作目录是 crm-app（Maven 跑测试时），所以 mt5-sim 在上一级。
 */
final class RepoFiles {
  private RepoFiles() {}

  /** mt5-sim 允许开户的组（{@code mt5-sim/src/main/resources/application.yml} 的 {@code mt5-sim.groups}） */
  static Set<String> simGroups() throws IOException {
    String yml = Files.readString(Path.of("../mt5-sim/src/main/resources/application.yml"));
    int from = yml.indexOf("groups:");
    int to = yml.indexOf("contract-sizes:", from);
    if (from < 0 || to < 0) throw new IllegalStateException("mt5-sim 的 application.yml 里找不到 groups / contract-sizes");
    Set<String> out = new TreeSet<>();
    Matcher m = Pattern.compile("^\\s*-\\s*'([^']+)'\\s*$", Pattern.MULTILINE).matcher(yml.substring(from, to));
    while (m.find()) out.add(m.group(1));
    return out;
  }

  /** crm-app 的主配置 application.yml 原文 */
  static String mainApplicationYml() throws IOException {
    return Files.readString(Path.of("src/main/resources/application.yml"));
  }
}
