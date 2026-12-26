ARG BUILD_JDK_IMAGE
ARG TOMCAT_IMAGE
FROM ${BUILD_JDK_IMAGE} AS build
RUN apt-get update && apt-get install -y --no-install-recommends git \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /build
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties LICENSE NOTICE ./
COPY gradle gradle
COPY third-party third-party
COPY app/build.gradle.kts app/
COPY hosted/build.gradle.kts hosted/
COPY integration/build.gradle.kts integration/
COPY qualification/rules/build.gradle.kts qualification/rules/
COPY app/src app/src
# This image has no Node, so the tests that start it are left out here. They run with the host's
# `./gradlew :app:test`, which CI runs too.
RUN LINKED_ARCHI_TEST_WITHOUT_NODE=1 ./gradlew --no-daemon --console=plain :app:test :app:shadowJar

FROM ${TOMCAT_IMAGE}
RUN apt-get update && apt-get install -y --no-install-recommends python3 python3-venv \
    && rm -rf /var/lib/apt/lists/*
COPY projectors/graph-projector /opt/linked-archi/graph-projector
RUN python3 -m venv /opt/linked-archi/python \
    && /opt/linked-archi/python/bin/pip install --no-cache-dir pyoxigraph==0.5.9 /opt/linked-archi/graph-projector
RUN groupadd --gid 10001 linkedarchi \
    && useradd --uid 10001 --gid 10001 --no-create-home linkedarchi \
    && mkdir -p /var/linked-archi \
    && chown 10001:10001 /var/linked-archi
COPY --from=build /build/app/build/libs/linked-archi-app.jar /opt/linked-archi/app.jar
COPY .local/runtime/converter.jar /opt/linked-archi/converter.jar
COPY .local/runtime/bpmn-converter.jar /opt/linked-archi/bpmn-converter.jar
COPY .local/runtime/plantuml-converter.jar /opt/linked-archi/plantuml-converter.jar
COPY .local/runtime/runtime-manifest.json /opt/linked-archi/runtime-manifest.json
USER 10001:10001
ENV DATA_DIR=/var/linked-archi \
    CONVERTER_JAR=/opt/linked-archi/converter.jar \
    SEMANTIC_ASSETS=/opt/linked-archi/semantic-assets/current
ENTRYPOINT ["java", "-Xmx1024m", "-jar", "/opt/linked-archi/app.jar"]
