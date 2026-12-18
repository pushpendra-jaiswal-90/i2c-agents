FROM sbtscala/scala-sbt:eclipse-temurin-21.0.8_9_1.11.7_3.7.3 AS build
WORKDIR /src
COPY build.sbt ./
COPY project/build.properties project/plugins.sbt ./project/
RUN sbt -batch erpAr/update agents/update api/update gateway/update
COPY . .
# JVM services only; the Scala.js browser client is built by web/Dockerfile
RUN sbt -batch gateway/test erpAp/test agents/test erpAr/assembly erpAp/assembly gateway/assembly agents/assembly api/assembly

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/erp-ar/target/scala-3.7.3/erp-ar.jar \
                  /src/erp-ap/target/scala-3.7.3/erp-ap.jar \
                  /src/gateway/target/scala-3.7.3/gateway.jar \
                  /src/agents/target/scala-3.7.3/agents.jar \
                  /src/api/target/scala-3.7.3/api.jar ./
# Servers: SERVICE=erp-ar | erp-ap | gateway | api.  Agents: override the entrypoint with `java -jar /app/agents.jar`.
ENV SERVICE=erp-ar
CMD ["sh", "-c", "exec java -jar /app/${SERVICE}.jar"]
