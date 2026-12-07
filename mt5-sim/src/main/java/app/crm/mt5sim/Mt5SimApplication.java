package app.crm.mt5sim;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/** MT5 模拟器入口。只给自测、CI 和联调用，不连任何真实 MT5。 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class Mt5SimApplication {
  public static void main(String[] args) {
    SpringApplication.run(Mt5SimApplication.class, args);
  }
}
