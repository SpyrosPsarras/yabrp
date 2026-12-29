# The program is the same for every processor, so it is built once on the machine that builds.
FROM --platform=$BUILDPLATFORM eclipse-temurin:21-jdk@sha256:a23dfdaf46f0fed2a5332565fe504fc02cfe0149ca68f6a58722ab96020cf68d AS build
WORKDIR /src
COPY . .
RUN ./gradlew --no-daemon --no-configuration-cache --max-workers=2 -Dorg.gradle.jvmargs=-Xmx1g -Pkotlin.compiler.execution.strategy=in-process :server:installDist \
    && mv server/build/install/server/bin/server server/build/install/server/bin/yabrp \
    && mkdir /data
# SQLite unpacks its library into /tmp otherwise, and Docker forbids programs there.
ARG TARGETARCH
RUN case "$TARGETARCH" in amd64) arch=x86_64 ;; arm64) arch=aarch64 ;; *) echo "No image for $TARGETARCH" >&2; exit 1 ;; esac \
    && mkdir /native && cd /native \
    && jar xf /src/server/build/install/server/lib/sqlite-jdbc-*.jar "org/sqlite/native/Linux-Musl/$arch/libsqlitejdbc.so" \
    && mv "org/sqlite/native/Linux-Musl/$arch/libsqlitejdbc.so" . && rm -r org

# No RUN below this line, so the arm64 image needs no emulator.
FROM eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70
LABEL org.opencontainers.image.source=https://github.com/SpyrosPsarras/yabrp org.opencontainers.image.licenses=MIT
COPY --from=build /src/server/build/install/server /app
COPY --from=build /native /app/native
COPY LICENSE NOTICE /app/
COPY server/src/main/resources/vehicles/open-ev-data-LICENCE.md /app/
# A new volume takes over this owner.
COPY --from=build --chown=1000:1000 /data /data
ENV PATH=/app/bin:/opt/java/openjdk/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
    YABRP_DATA_DIR=/data YABRP_METRICS_PORT=8081 JAVA_OPTS=-Xmx512m \
    SERVER_OPTS="-Dorg.sqlite.lib.path=/app/native -Dorg.sqlite.lib.name=libsqlitejdbc.so -Djava.awt.headless=true"
USER 1000:1000
VOLUME /data
EXPOSE 8080
# 8090 is the shared charger data server.
HEALTHCHECK --interval=30s --timeout=5s --start-period=40s CMD wget -qO /dev/null http://127.0.0.1:8080/healthz || wget -qO /dev/null http://127.0.0.1:8090/healthz || exit 1
ENTRYPOINT ["yabrp"]
