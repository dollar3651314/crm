# web 镜像（Nginx）：门户在 /，后台在 /admin/，/api 转给 crm-app。两个前端先用 npm run build 打好。
FROM nginx:1.27-alpine
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY portal/dist /usr/share/nginx/html
COPY admin/dist /usr/share/nginx/html/admin
