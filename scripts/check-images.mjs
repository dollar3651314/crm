#!/usr/bin/env node
// 第三方镜像钉版本 + digest 的检查（运维安全审查 🟡2，复审遗留 🟡 d）。不依赖任何库。CI basic 跑。
// 扫 Dockerfile 的 FROM、deploy/*.yml 和 .github/workflows/*.yml 的 image:：
//   每个第三方镜像都要写成 名字:版本@sha256:64 位；同一个 名字:版本 在各处的 digest 必须一样（改一处忘了别处会拦）。
//   只放过自己镜像的写法 ${CRM_<名字>_IMAGE:-crm-<名字>:local}（PR #6 运维安全 🟡5）；别的带变量的引用（第三方镜像用变量带默认值、FROM 后面跟变量）一律报错，
//   不然第三方镜像能借变量躲开检查。
// 局限：digest 和版本标签对不对应，这里不查（要连镜像仓库）；CI e2e 按 digest 拉得到、整套能起来，算间接核对。
import { readdirSync, readFileSync, existsSync, statSync } from 'node:fs';
import { join, resolve, dirname, relative } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const PINNED = /^([a-z0-9][a-z0-9._/-]*):([A-Za-z0-9._-]+)@sha256:([0-9a-f]{64})$/;
/** 自己的镜像：变量名 CRM_…_IMAGE，默认值是本机构建的 crm-…:local */
const OWN = /^\$\{CRM_[A-Z0-9_]+_IMAGE:-crm-[a-z0-9-]+:local\}$/;

/** Dockerfile 一类的文件名（Dockerfile、Dockerfile.prod、Containerfile、x.dockerfile） */
export const DOCKERFILE = /(^|\/)(?:Dockerfile|Containerfile)[^/]*$|\.dockerfile$/i;
/**
 * 从一个文件的文本里取出镜像引用：[{ ref, where }]。
 * 所有文件：FROM、image:。Dockerfile 一类的文件还认（PR #30 第 2 轮 🟡3）：解析器指令 # syntax=（拉的是前端镜像）、
 * COPY / ADD --from=、RUN --mount=…,from=（--from 写的是镜像名时也会去拉）；--from 写前面 FROM … AS 定义过的阶段名、或阶段序号时不算镜像。
 */
export function imageRefs(name, text) {
  const out = [];
  const stages = new Set();
  const docker = DOCKERFILE.test(name);
  text.split('\n').forEach((l, i) => {
    const add = (ref) => {
      if (!ref || OWN.test(ref) || ref === 'scratch' || stages.has(ref.toLowerCase()) || /^\d+$/.test(ref)) return;
      out.push({ ref, where: `${name}:${i + 1}` });
    };
    if (docker) {
      const syn = /^\s*#\s*syntax\s*=\s*(\S+)/i.exec(l);
      if (syn) { add(syn[1]); return; }
    }
    const from = /^\s*FROM\s+(?:--platform=\S+\s+)?(\S+)(?:\s+AS\s+(\S+))?/i.exec(l);
    if (from) {
      add(from[1]);
      if (from[2]) stages.add(from[2].toLowerCase());
      return;
    }
    if (docker) {
      for (const m of l.matchAll(/(?:^|\s)--from=["']?([^"'\s]+)/gi)) add(m[1]);
      for (const m of l.matchAll(/--mount=\S*?\bfrom=["']?([^"',\s]+)/gi)) add(m[1]);
    }
    const img = /^\s*image:\s*["']?([^"'\s#]+)/.exec(l);
    if (img) add(img[1]);
  });
  return out;
}

/**
 * Docker Hub 镜像的同一个名字：CI 的服务容器改写成 mirror.gcr.io/library/mysql（crm-ci-dockerhub#1），和编排里的 mysql、docker.io/library/mysql 是同一个镜像，
 * 按同一个名字比 digest（不然 CI 和编排各钉各的、改一处忘了别处就核不出来了）
 */
export function hubName(name) {
  return name.replace(/^(?:docker\.io|index\.docker\.io|registry-1\.docker\.io|mirror\.gcr\.io)\//, '').replace(/^library\//, '');
}

export function checkRefs(refs) {
  const problems = [];
  const seen = new Map();
  for (const { ref, where } of refs) {
    if (ref.includes('$')) {
      problems.push(`${where}：${ref} 用变量指定镜像（只许自己的 \${CRM_…_IMAGE:-crm-…:local}），第三方镜像要直接写 版本@sha256:digest`);
      continue;
    }
    const m = PINNED.exec(ref);
    if (!m) {
      problems.push(`${where}：${ref} 没有钉到 版本@sha256:digest`);
      continue;
    }
    const key = `${hubName(m[1])}:${m[2]}`;
    const prev = seen.get(key);
    if (prev && prev.digest !== m[3]) problems.push(`${where}：${key} 的 digest 和 ${prev.where} 不一样`);
    else if (!prev) seen.set(key, { digest: m[3], where });
  }
  return problems;
}

function files() {
  const out = [];
  const walk = (d) => {
    for (const f of readdirSync(d)) {
      if (['node_modules', 'target', 'dist', '.git'].includes(f)) continue;
      const p = join(d, f);
      if (statSync(p).isDirectory()) walk(p);
      else if (DOCKERFILE.test(f)) out.push(p);
    }
  };
  walk(ROOT);
  for (const d of ['deploy', '.github/workflows']) {
    const dir = join(ROOT, d);
    if (existsSync(dir)) for (const f of readdirSync(dir)) if (/\.ya?ml$/.test(f)) out.push(join(dir, f));
  }
  return out;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === resolve(process.argv[1])) {
  const refs = files().flatMap((p) => imageRefs(relative(ROOT, p), readFileSync(p, 'utf8')));
  const problems = checkRefs(refs);
  if (problems.length) {
    console.log(`镜像检查没有通过（${problems.length} 处）：`);
    for (const p of problems) console.log('- ' + p);
    process.exit(1);
  }
  console.log(`镜像检查通过：${refs.length} 处第三方镜像都钉了版本和 digest，同一版本各处一致`);
}
