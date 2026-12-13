# web 镜像（Nginx）：门户在 /，后台在 /admin/，/api 转给 crm-app。两个前端先用 npm run build 打好。
# 1.28.x 稳定版（PR #9 运维安全 🟡1；1.28.3，2026-12-10 docker pull 核对的摘要）
FROM nginx:1.28.3-alpine@sha256:a8b39bd9cf0f83869a2162827a0caf6137ddf759d50a171451b335cecc87d236
# 工作进程固定 2 个（默认 auto 按核数起，测试服核数多时 16 MB 上限不够；和 JVM 的 ActiveProcessorCount=2 一致，PR #6 运维安全 🟡1）
RUN sed -i 's/^worker_processes .*/worker_processes  2;/' /etc/nginx/nginx.conf && grep -q '^worker_processes  2;' /etc/nginx/nginx.conf
# 每个工作进程最多 256 个连接（镜像默认 1024；PR #29 第 3 轮 🟡2）：请求头没收完的连接不受 limit_conn 管，个数只能靠这里兜住。
# 含转给 crm-app 的那一端（一个转发中的请求占 2 个），2 个进程合计 512。按"每个连接请求头 ≤ 9 KB（1 KB + 4 × 2 KB）、免登录请求体 ≤ 4 KB"算，实测见项目地图第 4 节第 13 条
RUN sed -i 's/^\( *\)worker_connections .*/\1worker_connections  256;/' /etc/nginx/nginx.conf && grep -q '^ *worker_connections  256;' /etc/nginx/nginx.conf
# 站点内容（location）放 crm-site.conf；server 块（只听 80，或域名 + HTTPS）由 tls.sh 启动时生成到 conf.d/default.conf
COPY nginx.conf /etc/nginx/crm-site.conf
# http 级别的设置：证件上传的连接数区、只听 127.0.0.1:8079 的健康检查（web 被 OOM 杀的修复，PR #28 复审）
COPY http.conf /etc/nginx/conf.d/crm-http.conf
COPY --chmod=755 tls.sh /docker-entrypoint.d/50-crm-tls.sh
# 上一层代理的地址由环境变量 CRM_REAL_IP_FROM 给（默认空 = 不认任何 X-Forwarded-For），启动时生成配置
COPY --chmod=755 real-ip.sh /docker-entrypoint.d/40-crm-real-ip.sh
COPY portal/dist /usr/share/nginx/html
COPY admin/dist /usr/share/nginx/html/admin
