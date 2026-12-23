package archfixture.outbound;

import java.net.URI;
import javax.imageio.ImageIO;

/** 反例 #162 复审 🟡A P1：URI.toURL() 拿到 URL 交给 ImageIO.read，就会连出去取图；URI.create 本身不算 */
public class BadImageIo {
  Object go() throws Exception {
    return ImageIO.read(URI.create("http://example.test/a.png").toURL());
  }
}
