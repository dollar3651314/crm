// 压测造数、压测只对"非生产配置、本机起的整套"做（第 8 批 B8-4；任务书：造数脚本只在非生产配置下能跑，用 ProductionGuard 同一判断）。
//   - profile：和 crm-app 的 ProductionGuard 一样"默认按生产对待"——只有显式带了 dev / test / e2e / staging 其中一个才算非生产；
//     没设、只带 prod、prod 和非生产同时带，都按生产拒绝。名单和 Java 的 ProductionGuard.NON_PROD 由用例逐字核对（改了一边另一边就红）。
//   - 目标：docker 连的是本机（DOCKER_HOST 没设或是本机 unix 套接字），compose 项目名显式给出，项目里的 crm-app 不是用生产编排（compose.prod.yml）起的。
// 返回拒绝原因（null = 可以）。
export const NON_PROD = ['dev', 'test', 'e2e', 'staging'];

/** SPRING_PROFILES_ACTIVE 的值（逗号分隔，可带空格）→ 拒绝原因 */
export function profileRefusal(active) {
  const ps = String(active ?? '').split(',').map((s) => s.trim()).filter(Boolean);
  if (ps.includes('prod')) return `crm-app 带了 prod profile（${ps.join(',')}）：生产配置不造数、不压测`;
  if (!ps.some((p) => NON_PROD.includes(p))) return `crm-app 没有显式带非生产 profile（${ps.join(',') || '空'}；要 ${NON_PROD.join(' / ')} 其中一个）：按生产对待，不造数、不压测`;
  return null;
}

/** 从 ProductionGuard.java 源码读 NON_PROD（用例核对两边一致） */
export function javaNonProd(src) {
  const m = /public static final String NON_PROD = "([^"]+)";/.exec(src);
  return m ? m[1].split('|').map((s) => s.trim()) : null;
}

/** 环境变量这一半：项目名要显式给、docker 要连本机 */
export function envRefusal(env) {
  if (!env.CRM_LOADTEST_PROJECT) return '没有显式设 CRM_LOADTEST_PROJECT（docker compose -p 的项目名）：不知道对哪套造数';
  const h = env.DOCKER_HOST;
  if (h && !/^unix:\/\/\/(var\/)?run\/docker\.sock$/.test(h)) return `DOCKER_HOST=${h} 不是本机的 docker：可能连到服务器，不造数`;
  return null;
}

/** crm-app 容器的 inspect 结果（Config.Env、Config.Labels）→ 拒绝原因 */
export function containerRefusal(inspect) {
  if (!inspect) return '找不到这个项目的 crm-app 容器（先起整套）';
  const labels = inspect.Config?.Labels ?? {};
  const files = labels['com.docker.compose.project.config_files'] ?? '';
  if (/compose\.prod\.yml/.test(files)) return `crm-app 是用生产编排起的（${files}）：不造数、不压测`;
  const env = Object.fromEntries((inspect.Config?.Env ?? []).map((e) => [e.slice(0, e.indexOf('=')), e.slice(e.indexOf('=') + 1)]));
  return profileRefusal(env.SPRING_PROFILES_ACTIVE);
}
