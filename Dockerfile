FROM eclipse-temurin:25-jre-alpine

RUN apk add --no-cache curl procps screen \
    && addgroup -S -g 10001 neodash \
    && adduser -S -D -H -u 10001 -G neodash neodash

WORKDIR /app

# Build the release JAR before building the image. This keeps the image input
# immutable and avoids executing an unverified "latest" download at build time.
ARG JAR_FILE=target/NeoDash-3.0.0.jar
COPY ${JAR_FILE} /app/app.jar

RUN test -s /app/app.jar \
    && mkdir -p /app/data /app/servers \
    && chown -R neodash:neodash /app

ENV NEODASH_DATA_PATH=/app/data \
    NEODASH_SERVER_PATH=/app/servers

USER 10001:10001

EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=5s --start-period=20s --retries=3 \
    CMD ["curl", "--fail", "--silent", "http://127.0.0.1:8080/health"]

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
