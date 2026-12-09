# MT5 模拟器镜像：只在开发、CI、测试环境；生产编排里没有它。jar 由 Maven 先打好（可执行包带 -exec 后缀）。
FROM eclipse-temurin:25-jre
RUN useradd --system --uid 10001 sim
COPY target/crm-mt5-sim-0.1.0-SNAPSHOT-exec.jar /app/app.jar
USER sim
EXPOSE 8095
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
