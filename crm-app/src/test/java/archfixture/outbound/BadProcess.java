package archfixture.outbound;

/** 反例 N3（#160 复审）：ProcessBuilder、Runtime.exec 起外部进程（curl 之类就能连出去） */
public class BadProcess {
  Object go() throws Exception {
    return new ProcessBuilder("curl", "http://example.test/").start();
  }

  Object goExec() throws Exception {
    return Runtime.getRuntime().exec(new String[] {"curl", "http://example.test/"});
  }
}
