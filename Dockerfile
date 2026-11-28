FROM node:24-alpine AS frontend
WORKDIR /app/web
COPY web/package.json web/package-lock.json ./
RUN npm ci
COPY web/ ./
COPY docs/openapi.yaml /app/docs/openapi.yaml
RUN npm run build

FROM eclipse-temurin:21-jdk-alpine AS builder
WORKDIR /app
COPY . .
COPY --from=frontend /app/web/dist ./web/dist
RUN chmod +x gradlew && ./gradlew :server:shadowJar -x buildWeb --no-daemon

FROM eclipse-temurin:21-jre-alpine AS runtime
WORKDIR /app
RUN addgroup -S planner && adduser -S -G planner planner \
  && mkdir -p /app/data && chown planner:planner /app/data
COPY --from=builder --chown=planner:planner /app/server/build/libs/server-2.0.0-all.jar /app/app.jar
USER planner
ENV PORT=8080
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=3s --start-period=15s --retries=3 \
  CMD wget -q -O - "http://127.0.0.1:${PORT}/health/ready" >/dev/null || exit 1
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
