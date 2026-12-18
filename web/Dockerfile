# Build context: the repository root (needs scala/ for the Scala.js client and web/ for the app).
# 1. Scala.js: compile the browser client to an ES module (web/lib/i2c/main.js)
FROM sbtscala/scala-sbt:eclipse-temurin-21.0.8_9_1.11.7_3.7.3 AS scalajs
# Node runs the Scala.js unit tests: take Node 22 from the official image (distro packages can be too old for ES modules)
COPY --from=node:22-slim /usr/local/bin/node /usr/local/bin/node
WORKDIR /src/scala
COPY scala/build.sbt ./
COPY scala/project/build.properties scala/project/plugins.sbt ./project/
RUN sbt -batch webClient/update
COPY scala/shared ./shared
COPY scala/web-client ./web-client
RUN mkdir -p /src/web/lib && sbt -batch webClient/test webClient/fullLinkJS

# 2. Next.js (plain JavaScript)
FROM node:22-slim AS build
WORKDIR /app
COPY web/package.json web/package-lock.json ./
RUN npm ci
COPY web/ ./
COPY --from=scalajs /src/web/lib/i2c ./lib/i2c
RUN npx next telemetry disable && npm run build

FROM node:22-slim
WORKDIR /app
ENV NODE_ENV=production
COPY --from=build /app/package.json /app/next.config.mjs ./
COPY --from=build /app/node_modules ./node_modules
COPY --from=build /app/.next ./.next
EXPOSE 3000
CMD ["npx", "next", "start", "-p", "3000"]
