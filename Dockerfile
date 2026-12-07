# syntax=docker/dockerfile:1

# Stage 1: build the executable jar with the toolchain pinned by the Gradle wrapper.
FROM eclipse-temurin:17-jdk AS build
WORKDIR /workspace
COPY gradlew .
COPY gradle/wrapper/ gradle/wrapper/
COPY settings.gradle build.gradle ./
COPY src/ src/
RUN chmod +x gradlew && ./gradlew --no-daemon bootJar

# Stage 2: minimal runtime image, non-root, only JRE + jar.
FROM eclipse-temurin:17-jre AS runtime
WORKDIR /app
RUN useradd --system --uid 10001 appuser \
    && apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*
COPY --from=build /workspace/build/libs/*-SNAPSHOT.jar app.jar
USER appuser
EXPOSE 8090
ENV BANK_API_URL=http://bank_simulator:8080/payments
HEALTHCHECK --interval=10s --timeout=3s --start-period=20s --retries=5 \
    CMD curl -fsS http://localhost:8090/actuator/health || exit 1
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
