FROM eclipse-temurin:21-jdk-noble AS build

WORKDIR /workspace
COPY . .
RUN ./gradlew --no-daemon --no-configuration-cache installDist --console=plain

FROM eclipse-temurin:21-jre-noble

WORKDIR /app
RUN groupadd --system --gid 10001 mozgobolt \
    && useradd --system --uid 10001 --gid mozgobolt --home-dir /app --no-create-home \
        --shell /usr/sbin/nologin mozgobolt \
    && apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get upgrade -y --no-install-recommends \
    && apt-get install -y --no-install-recommends tini \
    && rm -rf /var/lib/apt/lists/*

COPY --from=build --chown=root:root /workspace/build/install/mozgobolt/ /app/
COPY --chown=root:root docker/java.security /app/java.security
RUN chmod -R a-w /app \
    && mkdir -p /app/data/vehicle-images \
    && chown 10001:10001 /app/data/vehicle-images

ENV HOST=0.0.0.0 \
    PORT=8080 \
    MALLOC_ARENA_MAX=2 \
    JAVA_TOOL_OPTIONS="-Duser.timezone=UTC -Djava.security.properties=/app/java.security -XX:InitialRAMPercentage=45.0 -XX:MaxRAMPercentage=45.0 -Xss256k -XX:MaxDirectMemorySize=128m -XX:MaxMetaspaceSize=256m -XX:+ExitOnOutOfMemoryError -Xlog:gc*,safepoint:stderr:time,uptime,level,tags"

EXPOSE 8080
STOPSIGNAL SIGTERM
USER 10001:10001
HEALTHCHECK --interval=15s --timeout=3s --start-period=30s --retries=3 \
    CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/${PORT:-8080} && printf 'GET /health HTTP/1.1\\r\\nHost: localhost\\r\\nConnection: close\\r\\n\\r\\n' >&3 && head -n 1 <&3 | grep -qE '^HTTP/1\\.[01] 200 '"]
ENTRYPOINT ["/usr/bin/tini", "--", "/app/bin/mozgobolt"]
