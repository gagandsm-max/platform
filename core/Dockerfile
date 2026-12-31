# ==============================================================================
# Platform Core Dockerfile (Clean-room Multi-stage Build)
# ==============================================================================

FROM maven:3.9.9-eclipse-temurin-21-alpine AS builder
WORKDIR /build

# Cache Maven dependencies. Maven Central can refuse a single request; retry
# the same command up to three times before the image build fails.
COPY pom.xml .
RUN set -eu; \
    attempt=1; \
    delay=5; \
    while :; do \
      if mvn -B -Dmaven.wagon.http.retryHandler.count=5 dependency:go-offline; then \
        break; \
      fi; \
      if [ "$attempt" -ge 3 ]; then \
        echo "mvn dependency:go-offline failed after 3 attempts" >&2; \
        exit 1; \
      fi; \
      sleep "$delay"; \
      delay=$((delay * 2)); \
      attempt=$((attempt + 1)); \
    done

# Copy source code and build application jar
COPY src ./src
RUN set -eu; \
    attempt=1; \
    delay=5; \
    while :; do \
      if mvn -B -Dmaven.wagon.http.retryHandler.count=5 clean package -DskipTests; then \
        break; \
      fi; \
      if [ "$attempt" -ge 3 ]; then \
        echo "mvn package failed after 3 attempts" >&2; \
        exit 1; \
      fi; \
      sleep "$delay"; \
      delay=$((delay * 2)); \
      attempt=$((attempt + 1)); \
    done

# ==============================================================================
# Runtime Stage
# ==============================================================================
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app

RUN apk add --no-cache curl tzdata \
    && addgroup -S platform \
    && adduser -S platform -G platform

COPY --from=builder /build/target/platform-core-*.jar /app/platform-core.jar
RUN chown -R platform:platform /app

USER platform
EXPOSE 8443

HEALTHCHECK --interval=10s --timeout=5s --start-period=30s --retries=3 \
    CMD curl -k -f https://127.0.0.1:8443/actuator/health || exit 1

ENTRYPOINT ["java", "-XX:+UseContainerSupport", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/platform-core.jar"]
