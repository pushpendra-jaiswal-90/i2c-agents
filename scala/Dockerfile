FROM sbtscala/scala-sbt:eclipse-temurin-21.0.8_9_1.11.7_3.7.3 AS build
WORKDIR /src
COPY build.sbt ./
COPY project/build.properties project/plugins.sbt ./project/
RUN sbt -batch erpAr/update agents/update api/update gateway/update
COPY . .
# JVM services only; the Scala.js browser client is built by web/Dockerfile
RUN sbt -batch gateway/test erpAp/test agents/test api/test erpAr/assembly erpAp/assembly gateway/assembly agents/assembly api/assembly

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/erp-ar/target/scala-3.7.3/erp-ar.jar \
                  /src/erp-ap/target/scala-3.7.3/erp-ap.jar \
                  /src/gateway/target/scala-3.7.3/gateway.jar \
                  /src/agents/target/scala-3.7.3/agents.jar \
                  /src/api/target/scala-3.7.3/api.jar ./
# OpenTelemetry: the Java agent traces HTTP, JDBC and MCP calls, and model calls carry GenAI spans. It is attached only
# when OTEL_EXPORTER_OTLP_ENDPOINT is set (compose profile "observability" runs Jaeger for that).
ADD --chmod=644 https://repo1.maven.org/maven2/io/opentelemetry/javaagent/opentelemetry-javaagent/2.34.0/opentelemetry-javaagent-2.34.0.jar /otel/opentelemetry-javaagent.jar
# Servers: SERVICE=erp-ar | erp-ap | gateway | api.  Agents: override the entrypoint with `java -jar /app/agents.jar`.
ENV SERVICE=erp-ar
CMD ["sh", "-c", "exec java ${OTEL_EXPORTER_OTLP_ENDPOINT:+-javaagent:/otel/opentelemetry-javaagent.jar -Dotel.service.name=i2c-${SERVICE}} -jar /app/${SERVICE}.jar"]
