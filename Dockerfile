### Build Stage ###
FROM gradle:8.14-jdk21-alpine AS builder
WORKDIR /app
COPY build.gradle settings.gradle ./
COPY gradle ./gradle

# 의존성 다운로드 및 캐싱(gradle 캐시 마운트 사용)
RUN --mount=type=cache,target=/home/gradle/.gradle \
    gradle dependencies --no-daemon

COPY src ./src

# Jar파일 빌드
RUN --mount=type=cache,target=/home/gradle/.gradle \
    gradle bootJar --no-daemon

RUN set -eu; \
    JAR=$(find /app/build/libs -maxdepth 1 -type f -name "*.jar" \
        ! -name "*-plain.jar" -print -quit); \
    test -n "$JAR"; \
    cp "$JAR" /app/app.jar





### Runtime Stage ###
FROM eclipse-temurin:21-jre

WORKDIR /app

RUN apt-get update \
    && apt-get install -y --no-install-recommends ffmpeg \
    && rm -rf /var/lib/apt/lists/*


RUN groupadd --system --gid 10001 spring \
    && useradd --system \
       --uid 10001 \
       --gid spring \
       --home-dir /app \
       --shell /usr/sbin/nologin spring

COPY --from=builder /app/app.jar /app/app.jar

#USER spring
USER 10001

ENV JAVA_TOOL_OPTIONS="-XX:+ExitOnOutOfMemoryError"

EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]