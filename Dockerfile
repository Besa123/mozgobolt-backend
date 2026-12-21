FROM eclipse-temurin:21-jdk-noble AS build

WORKDIR /workspace
COPY . .
RUN ./gradlew --no-daemon installDist --console=plain

FROM eclipse-temurin:21-jre-noble

WORKDIR /app
RUN groupadd --system --gid 10001 mozgobolt \
    && useradd --system --uid 10001 --gid mozgobolt --home-dir /app --no-create-home \
        --shell /usr/sbin/nologin mozgobolt \
    && mkdir -p /app/data/vehicle-images /app/logs \
    && chown -R mozgobolt:mozgobolt /app

COPY --from=build --chown=10001:10001 /workspace/build/install/mozgobolt/ /app/
COPY --chown=10001:10001 docker/java.security /app/java.security

ENV HOST=0.0.0.0 \
    PORT=8080 \
    MALLOC_ARENA_MAX=2 \
    JAVA_TOOL_OPTIONS="-Duser.timezone=UTC -Djava.security.properties=/app/java.security -XX:InitialRAMPercentage=65.0 -XX:MaxRAMPercentage=65.0 -XX:MaxMetaspaceSize=256m -XX:+ExitOnOutOfMemoryError -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/tmp/heapdump.hprof -Xlog:gc*,safepoint:stderr:time,uptime,level,tags"

EXPOSE 8080
STOPSIGNAL SIGTERM
USER 10001:10001
HEALTHCHECK --interval=15s --timeout=3s --start-period=30s --retries=3 \
    CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/${PORT:-8080} && printf 'GET /health HTTP/1.1\\r\\nHost: localhost\\r\\nConnection: close\\r\\n\\r\\n' >&3 && head -n 1 <&3 | grep -qE '^HTTP/1\\.[01] 200 '"]
ENTRYPOINT ["/app/bin/mozgobolt"]
