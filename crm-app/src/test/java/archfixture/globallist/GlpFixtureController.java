package archfixture.globallist;

import app.crm.admin.api.DataScoped;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.web.Paging;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** {@code app.crm.arch.GlobalListPermTest} 的反例：a、b 该红（KH-17；任一即可里混了 KH-16），c、d、e 不红（ZJ-01、KH-01、带客户号） */
@RestController
@RequestMapping("/api/admin/fixture-glp")
public class GlpFixtureController {
  @GetMapping("/a")
  @RequiresPermission("KH-17")
  @DataScoped
  public Paging.Page<String> kh17() {
    return null;
  }

  @GetMapping("/b")
  @RequiresPermission({"ZJ-01", "KH-16"})
  @DataScoped
  public Paging.Page<String> anyOf() {
    return null;
  }

  @GetMapping("/c")
  @RequiresPermission("ZJ-01")
  @DataScoped
  public Paging.Page<String> zj01() {
    return null;
  }

  @GetMapping("/d")
  @RequiresPermission("KH-01")
  @DataScoped
  public Paging.Page<String> customers() {
    return null;
  }

  @GetMapping("/{customerId}/e")
  @RequiresPermission("KH-17")
  @DataScoped
  public Paging.Page<String> ofCustomer() {
    return null;
  }
}
