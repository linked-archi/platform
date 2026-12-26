# The hosted service as one image: the service, the operator's import tool, the model codec with the kernel it
# pins, and a Workspace build with the metamodel files its page serves. `make hosted-image` builds it from this
# checkout, with the pins of config/runtime.env; the Workspace is built from WORKSPACE_COMMIT of its repository.
#
# An installation gives it a PostgreSQL database and an OpenID Connect client through the environment, its own
# settings as /etc/linked-archi/application.yml, and a volume at /var/lib/linked-archi for the model stores
# (docs/hosted-foundation.md, "Run the service's image"). examples/starter runs it.

ARG BUILD_JDK_IMAGE
ARG NODE_IMAGE
ARG HOSTED_JRE_IMAGE

# The node that the image runs, for the image's architecture.
FROM ${NODE_IMAGE} AS node

# The stages from here to the last one make files that are the same for every architecture. BUILDPLATFORM is the
# architecture of the computer that builds, so an image for amd64 and arm64 gets the same files, made once and
# without emulation. Only the last stage runs once for each architecture.

# The service's JAR and the operator's JAR. Their tests are not run here: they need Docker.
FROM --platform=$BUILDPLATFORM ${BUILD_JDK_IMAGE} AS jars
# A release gives its version. Without one, the JARs have the version of gradle.properties.
ARG VERSION
WORKDIR /build
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties LICENSE NOTICE ./
COPY gradle gradle
COPY third-party third-party
COPY app/build.gradle.kts app/
COPY hosted/build.gradle.kts hosted/
COPY integration/build.gradle.kts integration/
COPY qualification/rules/build.gradle.kts qualification/rules/
COPY app/src/main app/src/main
COPY hosted/src/main hosted/src/main
# `make prepare-app` leaves three examples for the upload prototype in a checkout, and Git ignores them. The service
# does not use them. Without them, the same commit gives the same JARs wherever the image is built.
RUN rm -rf app/src/main/resources/fixtures
# The cache keeps Gradle and the dependencies it fetched for the next build, not in the image.
RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew --no-daemon --console=plain ${VERSION:+"-Pversion=$VERSION"} :hosted:bootJar :app:shadowJar

# The model codec, then the packages it runs with and no others, and the list of those packages' licences.
FROM --platform=$BUILDPLATFORM ${NODE_IMAGE} AS codec
WORKDIR /build/model-codec
COPY LICENSE ../
COPY third-party ../third-party
COPY model-codec/package.json model-codec/package-lock.json model-codec/build.mjs model-codec/third-party-licences.mjs ./
COPY model-codec/src src
RUN --mount=type=cache,target=/root/.npm \
    npm ci && npm run build && npm ci --omit=dev && node third-party-licences.mjs

# The Workspace's package, built as its repository builds a candidate.
FROM --platform=$BUILDPLATFORM ${NODE_IMAGE} AS workspace
ARG WORKSPACE_REPOSITORY=https://github.com/linked-archi/workspace.git
ARG WORKSPACE_COMMIT
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates git \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /build/workspace
RUN test -n "${WORKSPACE_COMMIT}" \
    && git init --quiet . \
    && git fetch --quiet --depth 1 "${WORKSPACE_REPOSITORY}" "${WORKSPACE_COMMIT}" \
    && git checkout --quiet FETCH_HEAD
# The package says which commit it is, as a pre-release of the version after the last release: no release has it.
RUN --mount=type=cache,target=/root/.npm \
    npm ci \
    && next="$(node -p 'const [major, minor, patch] = require("./package.json").version.split("."); [major, minor, parseInt(patch, 10) + 1].join(".")')" \
    && npm pkg set version="${next}-commit.$(git rev-parse --short=12 HEAD)" \
    && npm run build \
    && mkdir /build/package && npm pack --ignore-scripts --pack-destination /build/package

# What the image holds, as settings the service reads from its working folder, beside an installation's own. The
# two digests are those of this build: the service checks at each start that the files are still these. The codec
# names the digest of its kernel's assets, so that one implementation computes it. The folders are those of the image.
FROM --platform=$BUILDPLATFORM ${NODE_IMAGE} AS settings
WORKDIR /opt/linked-archi
COPY --from=codec /build/model-codec/dist model-codec/dist
COPY --from=codec /build/model-codec/node_modules model-codec/node_modules
COPY --from=workspace /build/package/ workspace/
RUN <<'EOF'
set -eu
mkdir /opt/linked-archi/config
archive="$(ls /opt/linked-archi/workspace/*.tgz)"
archive_sha256="$(sha256sum "$archive" | cut -d ' ' -f 1)"
printf '{"describe":true}' > /tmp/describe.json
assets_sha256="$(cd /tmp && node /opt/linked-archi/model-codec/dist/model-codec.cjs describe.json \
  | node -e 'process.stdout.write(JSON.parse(require("node:fs").readFileSync(0, "utf8")).bundledAssetsSha256)')"
rm /tmp/describe.json
cat > /opt/linked-archi/config/application.yml <<YAML
linked-archi:
  models:
    git-root: /var/lib/linked-archi/editing-git
    codec: /opt/linked-archi/model-codec/dist/model-codec.cjs
    bundle-directory: /var/lib/linked-archi/metamodel-bundles
  workspace-delivery:
    archive: $archive
    sha256: $archive_sha256
    metamodel-assets: /opt/linked-archi/model-codec/node_modules/@linked.archi/kernel/assets
    metamodel-sha256: $assets_sha256
YAML
cat /opt/linked-archi/config/application.yml
EOF

FROM ${HOSTED_JRE_IMAGE}
# The base image can be weeks old, so Ubuntu's updates are installed first.
# git: the Git model store. ssh: a model bound to repositories of a Git host.
RUN apt-get update && apt-get upgrade -y && apt-get install -y --no-install-recommends git openssh-client \
    && rm -rf /var/lib/apt/lists/*
# The model codec runs with the node it was built with.
COPY --from=node /usr/local/bin/node /usr/local/bin/node
RUN groupadd --gid 10001 linkedarchi \
    && useradd --uid 10001 --gid 10001 --no-create-home linkedarchi \
    && mkdir -p /var/lib/linked-archi /etc/linked-archi \
    && chown 10001:10001 /var/lib/linked-archi
WORKDIR /opt/linked-archi
# NOTICE says where the licences of everything in the image are.
COPY LICENSE NOTICE ./
COPY --from=node /usr/local/LICENSE node-LICENSE
COPY --from=jars /build/hosted/build/libs/linked-archi-hosted.jar /build/app/build/libs/linked-archi-app.jar ./
COPY --from=codec /build/model-codec/package.json /build/model-codec/package-lock.json model-codec/
COPY --from=codec /build/model-codec/dist model-codec/dist
COPY --from=codec /build/model-codec/node_modules model-codec/node_modules
COPY --from=workspace /build/package/ workspace/
COPY --from=settings /opt/linked-archi/config config
# The service needs the folder of the metamodel bundles to exist when it starts. Made at each start, so that an
# empty volume is enough.
COPY <<'EOF' /opt/linked-archi/start-hosted.sh
#!/bin/sh
set -eu
mkdir -p /var/lib/linked-archi/editing-git /var/lib/linked-archi/metamodel-bundles
exec "$@"
EOF
USER 10001:10001
# The service listens on every address of the container; the deployment decides where the port is published.
ENV HOSTED_PORT=8080 \
    SERVER_ADDRESS=0.0.0.0 \
    SPRING_CONFIG_ADDITIONAL_LOCATION=optional:file:/etc/linked-archi/
EXPOSE 8080
# These replace the labels of the base image, which describe Ubuntu. A release gives the last three; in any other
# build they are empty.
ARG VERSION
ARG REVISION
ARG CREATED
LABEL org.opencontainers.image.title="Linked.Archi Platform" \
      org.opencontainers.image.description="The Linked.Archi platform's hosted service, with the EA Workspace it serves" \
      org.opencontainers.image.source="https://github.com/linked-archi/platform" \
      org.opencontainers.image.documentation="https://linked-archi.github.io/platform/" \
      org.opencontainers.image.licenses="Apache-2.0" \
      org.opencontainers.image.version="${VERSION}" \
      org.opencontainers.image.revision="${REVISION}" \
      org.opencontainers.image.created="${CREATED}"
ENTRYPOINT ["sh", "/opt/linked-archi/start-hosted.sh"]
CMD ["java", "-Xmx1024m", "-jar", "/opt/linked-archi/linked-archi-hosted.jar"]
