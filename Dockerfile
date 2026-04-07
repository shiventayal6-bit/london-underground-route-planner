# ── Stage 1: build fat JAR ────────────────────────────────────────────────────
FROM eclipse-temurin:21-jdk-alpine AS builder
WORKDIR /app

# Copy Gradle wrapper + build config first so dependency layers are cached
# and only rebuilt when build.gradle changes, not on every source change.
COPY gradlew gradlew.bat* ./
COPY gradle/ gradle/
COPY build.gradle ./
RUN chmod +x gradlew
RUN ./gradlew dependencies --no-daemon -q 2>/dev/null || true

# Copy source and produce the shadow (uber) JAR
COPY src/ src/
RUN ./gradlew shadowJar --no-daemon -x test -x lintKotlin

# ── Stage 2: minimal runtime image ───────────────────────────────────────────
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app

COPY --from=builder /app/build/libs/*-all.jar app.jar

# Railway injects $PORT; default to 8080 for local docker run
EXPOSE 8080

CMD ["java", "-jar", "app.jar"]
