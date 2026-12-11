# syntax=docker/dockerfile:1

# ---- Build: the server jar with its dependencies, and the production frontend ----
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src

# The wrapper first, so the Gradle download is cached between builds
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle ./gradle
RUN sh ./gradlew --no-daemon --version

COPY src ./src
RUN sh ./gradlew --no-daemon --console=plain jsBrowserDistribution installServer

# ---- Run ----
FROM eclipse-temurin:21-jre

# A fixed UID, so a mounted key file can be owned by it (chown 10001)
RUN groupadd --system --gid 10001 omnibus \
    && useradd --system --uid 10001 --gid omnibus --home-dir /app --shell /usr/sbin/nologin omnibus

WORKDIR /app
COPY --from=build /src/build/server/lib ./lib
COPY --from=build /src/build/dist/js/productionExecutable ./static

# Everything else (database, login, GCS) comes from the environment at run time
ENV PORT=8080 \
    STATIC_DIR=/app/static

USER omnibus
EXPOSE 8080

CMD ["java", "-XX:MaxRAMPercentage=60", "-cp", "/app/lib/*", "org.btmonier.server.ServerKt"]
