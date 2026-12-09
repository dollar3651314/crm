# mt-gateway 镜像：只装运行时，jar 由 Maven 先打好。只挂在 Docker 内部网络上，不映射端口（技术方案 1.3）。
FROM eclipse-temurin:25-jre-noble@sha256:22979b66470fe2b26bfe2716793388ddcc131cc6965772f1d0383c8154138fdd
RUN useradd --system --uid 10001 gateway
COPY target/crm-mt-gateway-0.1.0-SNAPSHOT.jar /app/app.jar
USER gateway
EXPOSE 8090
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
