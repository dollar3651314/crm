# crm-app 镜像：只装运行时，jar 由 CI（或本机）先用 Maven 打好（mvn -f crm-app/pom.xml package）。
FROM eclipse-temurin:25-jre-noble@sha256:22979b66470fe2b26bfe2716793388ddcc131cc6965772f1d0383c8154138fdd
RUN useradd --system --uid 10001 crm \
    && mkdir -p /var/lib/crm/kyc \
    && chown 10001:10001 /var/lib/crm/kyc \
    && chmod 700 /var/lib/crm/kyc
COPY target/crm-app-0.1.0-SNAPSHOT.jar /app/app.jar
USER crm
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
