# web 镜像（Nginx）：门户在 /，后台在 /admin/，/api 转给 crm-app。两个前端先用 npm run build 打好。
FROM nginx:1.27.5-alpine@sha256:65645c7bb6a0661892a8b03b89d0743208a18dd2f3f17a54ef4b76fb8e2f2a10
# 工作进程固定 2 个（默认 auto 按核数起，测试服核数多时 16 MB 上限不够；和 JVM 的 ActiveProcessorCount=2 一致，PR #6 运维安全 🟡1）
RUN sed -i 's/^worker_processes .*/worker_processes  2;/' /etc/nginx/nginx.conf && grep -q '^worker_processes  2;' /etc/nginx/nginx.conf
# 站点内容（location）放 crm-site.conf；server 块（只听 80，或域名 + HTTPS）由 tls.sh 启动时生成到 conf.d/default.conf
COPY nginx.conf /etc/nginx/crm-site.conf
COPY --chmod=755 tls.sh /docker-entrypoint.d/50-crm-tls.sh
# 上一层代理的地址由环境变量 CRM_REAL_IP_FROM 给（默认空 = 不认任何 X-Forwarded-For），启动时生成配置
COPY --chmod=755 real-ip.sh /docker-entrypoint.d/40-crm-real-ip.sh
COPY portal/dist /usr/share/nginx/html
COPY admin/dist /usr/share/nginx/html/admin
