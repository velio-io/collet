ARG COLLET_CORE_VERSION="0.0.0-local"
ARG COLLET_VERSION="0.0.0-local"
ARG COLLET_REVISION="docker-build"
# Release builds supply the independently resolved optional package versions.
ARG COLLET_COMPATIBILITY_VERSIONS="{io.velio/collet-action-http \"0.0.0-local\" io.velio/collet-action-file \"0.0.0-local\" io.velio/collet-action-jdbc \"0.0.0-local\" io.velio/collet-action-s3 \"0.0.0-local\" io.velio/collet-action-queue \"0.0.0-local\" io.velio/collet-action-odata \"0.0.0-local\" io.velio/collet-action-jslt \"0.0.0-local\" io.velio/collet-action-llm \"0.0.0-local\" io.velio/collet-action-sparql \"0.0.0-local\" io.velio/collet-action-vega \"0.0.0-local\" io.velio/collet-action-lucene \"0.0.0-local\"}"

FROM node:22-bookworm-slim AS node
FROM babashka/babashka:1.12.218 AS babashka

FROM clojure:temurin-25-tools-deps AS builder

COPY --from=node /usr/local/ /usr/local/
COPY --from=babashka /usr/local/bin/bb /usr/local/bin/bb

ARG COLLET_CORE_VERSION
ARG COLLET_VERSION
ARG COLLET_REVISION
ARG COLLET_COMPATIBILITY_VERSIONS

WORKDIR /build

COPY scripts/prepare-llm-sdk.bb /build/scripts/prepare-llm-sdk.bb
COPY patches/clojure-llm-sdk-0.6.4-lifecycle.patch /build/patches/clojure-llm-sdk-0.6.4-lifecycle.patch
RUN bb scripts/prepare-llm-sdk.bb

COPY LICENSE /build/LICENSE
COPY deps.edn /build/deps.edn
COPY build /build/build
COPY collet-core /build/collet-core
COPY collet-app /build/collet-app
COPY docs /build/docs
COPY README.md /build/README.md
COPY collet-action-http /build/collet-action-http
COPY collet-action-file /build/collet-action-file
COPY collet-action-jdbc /build/collet-action-jdbc
COPY collet-action-s3 /build/collet-action-s3
COPY collet-action-queue /build/collet-action-queue
COPY collet-action-odata /build/collet-action-odata
COPY collet-action-jslt /build/collet-action-jslt
COPY collet-action-llm /build/collet-action-llm
COPY collet-action-sparql /build/collet-action-sparql
COPY collet-action-vega /build/collet-action-vega
COPY collet-action-lucene /build/collet-action-lucene

RUN clojure -T:build build :module :collet-app \
      :versions "{io.velio/collet-core \"${COLLET_CORE_VERSION}\" \
                  io.velio/collet-app \"${COLLET_VERSION}\"}" \
      :compatibility-versions "${COLLET_COMPATIBILITY_VERSIONS}"


FROM eclipse-temurin:25.0.5.1_2-jre-resolute

ARG COLLET_VERSION
ARG COLLET_REVISION

LABEL org.opencontainers.image.version="${COLLET_VERSION}" \
      org.opencontainers.image.revision="${COLLET_REVISION}"

ENV JMX_PORT=8080
ENV PIPELINE_SPEC="{}"
ENV PIPELINE_CONFIG="{}"
ENV COLLET_DATA_DIR="./.collet"
ENV TINI_VERSION=v0.19.0

# for local builds
#RUN mkdir -p /root/.m2/repository/io
#ADD velio /root/.m2/repository/io/velio

RUN mkdir -p /app
COPY --from=builder /build/collet-app/target/collet.jar /app/collet.jar

RUN mkdir /app/jmx
COPY collet-app/resources/jmx_prometheus_javaagent-0.20.0.jar /app/jmx/jmx_prometheus_javaagent-0.20.0.jar
COPY collet-app/resources/jmx.yaml /app/jmx/jmx.yaml

ARG TARGETPLATFORM
ARG TINI_ARCH
ARG WGET_VERSION=1.25.0-2ubuntu4.4

RUN apt-get update && \
    apt-get install -y --no-install-recommends wget="${WGET_VERSION}" && \
    echo "Building for ${TARGETPLATFORM}" && \
    case ${TARGETPLATFORM} in \
         "linux/amd64")  TINI_ARCH=amd64  ;; \
         "linux/arm64")  TINI_ARCH=arm64  ;; \
         "linux/arm/v7") TINI_ARCH=armhf  ;; \
         "linux/arm/v6") TINI_ARCH=armel  ;; \
         "linux/386")    TINI_ARCH=i386   ;; \
    esac && \
    wget -O /tini https://github.com/krallin/tini/releases/download/${TINI_VERSION}/tini-${TINI_ARCH} && \
    apt-get purge -y --auto-remove wget && \
    rm -rf /var/lib/apt/lists/*

RUN chmod +x /tini

WORKDIR /app

ENTRYPOINT ["/tini", "--"]

CMD java \
-XX:+UseContainerSupport -XX:InitialRAMPercentage=40.0 -XX:MaxRAMPercentage=80.0 \
--add-exports=java.base/jdk.internal.ref=ALL-UNNAMED \
--add-exports=java.base/sun.nio.ch=ALL-UNNAMED \
--add-exports=jdk.unsupported/sun.misc=ALL-UNNAMED \
--add-exports=jdk.compiler/com.sun.tools.javac.file=ALL-UNNAMED \
--add-opens=jdk.compiler/com.sun.tools.javac=ALL-UNNAMED \
--add-opens=java.base/java.lang=ALL-UNNAMED \
--add-opens=java.base/java.lang.reflect=ALL-UNNAMED \
--add-opens=java.base/java.io=ALL-UNNAMED \
--add-opens=java.base/java.util=ALL-UNNAMED \
--add-opens=java.base/java.nio=ALL-UNNAMED \
--add-opens=java.base/sun.nio.ch=ALL-UNNAMED \
--enable-native-access=ALL-UNNAMED \
-javaagent:/app/jmx/jmx_prometheus_javaagent-0.20.0.jar=$JMX_PORT:/app/jmx/jmx.yaml \
-jar collet.jar -s "${PIPELINE_SPEC}" -c "${PIPELINE_CONFIG}"
