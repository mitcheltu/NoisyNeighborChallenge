FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /app
COPY pom.xml .
COPY src/main src/main
RUN mvn -q package

FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /app/target/lab.jar lab.jar
COPY data/flights flights
ENV LAB_FLIGHTS=/app/flights
# keepalive: drop idle connections before ClickHouse does. nodelay: without it, replies can stall for about 40 ms.
# exit on OOM: a half-dead gateway would accept connections and never answer. Compose restarts it.
ENTRYPOINT ["java", "-Xmx512m", "-XX:+ExitOnOutOfMemoryError", "-Djdk.httpclient.keepalive.timeout=5", "-Dsun.net.httpserver.nodelay=true", \
    "-Dsun.net.httpserver.maxIdleConnections=2000", "-cp", "lab.jar"]
CMD ["lab.GatewayMain"]
