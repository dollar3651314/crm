# crm-app 镜像：只装运行时，jar 由 CI（或本机）先用 Maven 打好（mvn -f crm-app/pom.xml package）。
FROM eclipse-temurin:25-jre-noble@sha256:22979b66470fe2b26bfe2716793388ddcc131cc6965772f1d0383c8154138fdd
# 证件目录（第 2 轮 🔴C、Amos 2026-12-12 裁决：改 Dockerfile、不要 init 容器）：属主 crm、属组 crm（useradd 建的同名组，组号由系统分配，
# 所以按名字 chown，不写数字），权限 700；compose 的命名卷第一次挂到这里时继承。证件文件本身由 crm-app 建成 600（DocCrypto.encryptFile，🟢7）
RUN useradd --system --uid 10001 --user-group crm \
    && mkdir -p /var/lib/crm/kyc \
    && chown crm:crm /var/lib/crm/kyc \
    && chmod 700 /var/lib/crm/kyc
COPY target/crm-app-0.1.0-SNAPSHOT.jar /app/app.jar
# 当前版本（crm-regression-fix-b：超管在后台顶栏看得到跑的是哪个提交）：CI 构建镜像时传 --build-arg REVISION=<完整提交号>；本机、e2e 构建不传，后台显示"版本未知"
ARG REVISION=
ENV CRM_REVISION=${REVISION}
USER crm
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
