# Build stage: Gradle 7.3.3 wrapper needs JDK 11-17.
FROM eclipse-temurin:17-jdk-alpine AS build
WORKDIR /src
COPY gradlew build.gradle settings.gradle ./
COPY gradle ./gradle
RUN ./gradlew --no-daemon --version > /dev/null
COPY src ./src
RUN ./gradlew --no-daemon -q jar

# Runtime: JRE + FFmpeg. Run with --user <PUID>:<PGID> so recordings are owned like SageTV's files.
FROM eclipse-temurin:17-jre-alpine
RUN apk add --no-cache ffmpeg
COPY --from=build /src/build/libs/sagetv-test-encoder.jar /app/sagetv-test-encoder.jar
COPY docker/entrypoint.sh /app/entrypoint.sh
RUN chmod +x /app/entrypoint.sh && mkdir -p /var/tv
ENV PORTS=9000 \
    BIND=0.0.0.0 \
    RECORDING_DIR=/var/tv \
    MAPPINGS= \
    FAIL_AFTER=0 \
    FAIL_EVERY=1
EXPOSE 9000
VOLUME ["/var/tv"]
ENTRYPOINT ["/app/entrypoint.sh"]
