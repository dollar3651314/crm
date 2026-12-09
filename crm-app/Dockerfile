# crm-app 镜像：只装运行时，jar 由 CI（或本机）先用 Maven 打好（mvn -f crm-app/pom.xml package）。
FROM eclipse-temurin:25-jre
RUN useradd --system --uid 10001 crm
COPY target/crm-app-0.1.0-SNAPSHOT.jar /app/app.jar
USER crm
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
