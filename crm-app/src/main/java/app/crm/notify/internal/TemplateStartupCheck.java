package app.crm.notify.internal;

import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateText;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Component;

/**
 * 启动时查通知模板（PR #19 运维安全审查 🟢2、测试审查 🟡3 的"库里的检查"）：Flyway 跑完后，目录里每个模板键当前版本的中文、英文两行都在，
 * 并且都过保存时同一个检查（{@link TemplateText#check}）。不过就拒绝启动，说清缺哪个键、哪种语言、哪个字段有什么问题——
 * 不然要到发信那一刻才抛错，重置 2FA、邀请员工这些业务整笔 500。
 * 管的是"不经过保存接口写进表里的"：迁移脚本（M3 只看得见迁移文件）、有人直接改库。
 */
@Component
class TemplateStartupCheck implements SmartInitializingSingleton {
  private final TemplateRepo repo;

  TemplateStartupCheck(TemplateRepo repo) {
    this.repo = repo;
  }

  @Override
  public void afterSingletonsInstantiated() {
    List<String> p = problems(repo.allCurrent());
    if (!p.isEmpty()) throw new IllegalStateException("通知模板不完整或写法不对，拒绝启动（修好库里的模板再启动，见项目地图第 29 条）：" + String.join("；", p));
  }

  /** 当前版本的行（每个键最大版本号的那几行，allCurrent；只有中文行的那一版算缺英文）里的问题；空 = 没问题 */
  static List<String> problems(List<TemplateRepo.Row> current) {
    Map<String, Map<String, TemplateRepo.Row>> byKey = new LinkedHashMap<>();
    for (TemplateRepo.Row r : current) byKey.computeIfAbsent(r.key(), k -> new LinkedHashMap<>()).put(r.lang(), r);
    List<String> out = new ArrayList<>();
    for (TemplateKey k : TemplateKey.values()) {
      Map<String, TemplateRepo.Row> m = byKey.getOrDefault(k.name(), Map.of());
      TemplateRepo.Row zh = m.get("zh");
      TemplateRepo.Row en = m.get("en");
      if (zh == null || en == null) {
        out.add(k + " 当前版本缺" + (zh == null ? "中文" : "") + (en == null ? "英文" : ""));
        continue;
      }
      TemplateText.check(k, new TemplateText.Draft(zh.subject(), zh.body()), new TemplateText.Draft(en.subject(), en.body()))
          .forEach((f, pr) -> out.add(k + "/" + f + "：" + pr.code() + (pr.detail() == null ? "" : " " + pr.detail())));
    }
    return out;
  }
}
