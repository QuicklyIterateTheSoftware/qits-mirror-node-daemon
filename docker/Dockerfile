# HOW THE NODE MIRROR IS BUILT — qits-system-runner-daemon's docker/Dockerfile with this repository's
# names, and a base that carries git instead of a docker CLI (qits-3003).
#
# THE ARTIFACT IS AN IMAGE. The node mirror is the static `qits-mirror-node` binary running inside a
# container the system runner starts on its node (`qits-system-runner-mirror-<id8>`, `--network
# host`, `--restart unless-stopped`, its state volume at /var/lib/qits-mirror-node). So the last
# stage, and the default target, is `image`: the binary and git, pushed as
# `<registry>/qits/qits-mirror-node:<version>`. The `binary` target exports the bare file for the
# daemon archetype's `build daemon` and for a developer; nothing publishes it. The binary's smoke runs
# in the `build` stage, which every target reaches.
#
# The toolchain image is `docker/Dockerfile.musl-builder`, built first and named here by
# BUILDER_IMAGE; its LAST stage must stay the toolchain, which is why the build stages live in this
# file and not in that one.
#
# A developer's build is two lines:
#
#     docker build -t qits/graalvmce-musl-builder:jdk-25 -f docker/Dockerfile.musl-builder docker/
#     docker build -t qits-mirror-node:dev -f docker/Dockerfile .
#
# (`--target binary --output type=local,dest=out` instead of `-t` for the file alone.)
#
ARG BUILDER_IMAGE=qits/graalvmce-musl-builder:jdk-25

# --- stage `build`: the musl native compile -------------------------------------------------------
# USER root because the base image ends on 1001 and the checkout arrives owned by root.
FROM ${BUILDER_IMAGE} AS build
USER root
WORKDIR /qits-build

# The whole reactor; `.dockerignore` keeps target/ and out/ out of the context.
COPY . .

# Maven Central through qits-mirror's cache, https://mirror.qits.$QITS_DOMAIN/mirror/maven/central,
# which answers 401 anonymously on the edge: the two secret mounts on the mvnw RUN below are the
# credential, exported as the QITS_MAVEN_AUTH_USR/QITS_MAVEN_AUTH_PSW `.qits-maven-settings.xml`
# reads. The daemon archetype's recipe names both secrets; without these mounts they do nothing.
# The hosted repository's url is exported too, as every sibling does, though nothing in this reactor
# resolves from it.
ARG QITS_DOMAIN=wohlben.eu
ARG QITS_MAVEN_REPOSITORY_URL
ARG QITS_MAVEN_CENTRAL_URL

# `quarkus.native.container-build=false`: we are already inside the container it would have launched.
#
# The `ldd` assertion rides on the same RUN because this is where the binary is: GraalVM emits a
# static-pie executable, so `file` never says "statically linked".
#
# `makeBom` rides on the same invocation so the QA build and the release build are byte-identical LLB
# and the release's `target=sbom` export is a cache hit. cyclonedx.skipNotDeployed=false is
# load-bearing (qits-ci-daemon's Dockerfile has the measurement): `mirror-node` is packaging quarkus
# and skips maven-deploy, and the plugin silently skips deploy-skipping modules without it.
RUN --mount=type=secret,id=qits-client-id \
    --mount=type=secret,id=qits-client-secret \
    export QITS_MAVEN_AUTH_USR="$(cat /run/secrets/qits-client-id 2>/dev/null || true)"; \
    export QITS_MAVEN_AUTH_PSW="$(cat /run/secrets/qits-client-secret 2>/dev/null || true)"; \
    export QITS_MAVEN_REPOSITORY_URL="${QITS_MAVEN_REPOSITORY_URL:-https://registry.qits.$QITS_DOMAIN/artifacts/maven/maven}"; \
    export QITS_MAVEN_CENTRAL_URL="${QITS_MAVEN_CENTRAL_URL:-https://mirror.qits.$QITS_DOMAIN/mirror/maven/central}"; \
    for url in "$QITS_MAVEN_REPOSITORY_URL" "$QITS_MAVEN_CENTRAL_URL"; do \
      host=; \
      case "$url" in https://*) host=${url#https://}; host=${host%%/*}; host=${host%:[0-9]*} ;; esac; \
      case "$host" in \
        *[!A-Za-z0-9.-]* | "") QITS_MAVEN_AUTH_USR=; QITS_MAVEN_AUTH_PSW= ;; \
        *.qits."$QITS_DOMAIN") ;; \
        *) QITS_MAVEN_AUTH_USR=; QITS_MAVEN_AUTH_PSW= ;; \
      esac; \
    done; \
    ./mvnw -B -ntp -s .qits-maven-settings.xml -pl mirror-node -am package -Dnative -DskipTests \
      -Dquarkus.native.container-build=false \
      org.cyclonedx:cyclonedx-maven-plugin:2.9.1:makeBom \
      -DoutputFormat=json -DoutputName=sbom -DschemaVersion=1.6 \
      -Dcyclonedx.skipNotDeployed=false \
 && ldd mirror-node/target/qits-mirror-node 2>&1 | grep -qE "statically linked|not a dynamic executable"

# --- the binary's smoke (qits-3756) ----------------------------------------------------------------
# Run here, in the stage that makes the binary, because every target reaches it: `image` (what the
# release's image lease builds, the default target), `binary` (the archetype's `build daemon`) and
# `sbom`. Until qits-3756 it was the retired qits-ci `release-request:` slot's, run on the exported
# file; the probes are that slot's, word for word.
#
# THE VERSION PROBE: `--version` prints `qits-mirror-node <version>`, answered before Quarkus starts,
# so stdout is exactly that one line — the version the image will be tagged with. Run under `env -i`,
# so nothing of this RUN's environment (the build args among it) can stand in for it.
#
# THE NO-ENVIRONMENT PROBE: the one line an operator who ran the image bare gets, exit 2. The suite
# cannot see a native-image startup failure; this can.
RUN binary=mirror-node/target/qits-mirror-node; \
    expected=$(sed -n 's:^    <version>\(.*\)</version>$:\1:p' pom.xml | head -1); \
    printed=$(env -i "$binary" --version); \
    [ -n "$expected" ] && [ "$printed" = "qits-mirror-node $expected" ] || { \
      echo "the binary printed '$printed', the tree carries '$expected'" >&2; \
      exit 1; \
    }; \
    code=0; \
    env -i "$binary" >/dev/null 2>&1 || code=$?; \
    [ "$code" = 2 ] || { echo "the mirror binary started with no environment exited $code, expected 2" >&2; exit 1; }; \
    echo "qits-mirror-node built: $printed, $(sha256sum "$binary" | cut -d' ' -f1)"

# --- sbom -----------------------------------------------------------------------------------------
# The mirror-node module's CycloneDX document, reached with `--opt target=sbom --output
# type=local`. BEFORE the `image` stage on purpose: the last stage is what a plain build produces,
# and that must stay the artifact.
FROM scratch AS sbom
COPY --from=build /qits-build/mirror-node/target/sbom.json /sbom.json

# --- binary ---------------------------------------------------------------------------------------
# The bare file: `--opt target=binary --output type=local,dest=out` writes `out/qits-mirror-node`.
# Not released — the image below is.
FROM scratch AS binary
COPY --from=build /qits-build/mirror-node/target/qits-mirror-node /qits-mirror-node

# --- image ----------------------------------------------------------------------------------------
# THE ARTIFACT, AND THE DEFAULT TARGET: `<registry>/qits/qits-mirror-node:<version>`.
#
# Alpine, because the mirror shells `git` for every clone, fetch and served request, and the static
# binary needs no libc from the base. `git-daemon` is not the daemon: it is the Alpine package that
# carries /usr/libexec/git-core/git-http-backend, which the `git` package does not (maven-base's
# Dockerfile has the same note) — without it every request the mirror serves answers 500. The RUN
# asserts the CGI is there, so an image without it is a red build rather than a mirror that serves
# nothing. Pinned to a minor, not `latest`: an image is a release, and the git in it should not move
# between two builds of one tag. A bare Docker Hub name on purpose — the platform's builder rewrites
# docker.io to its mirror.
#
# NON-ROOT, like every other image on the estate: uid 10001, which owns the state directory. Docker
# seeds a fresh named volume from whatever the image has at the mount path, ownership included, so
# the runner's state volume arrives writable by the mirror without a chown of its own. The same holds
# for the artifacts cache (qits-3004): the runner mounts qits-system-runner-mirror-artifacts-<id8> at
# /var/lib/qits-mirror-node-artifacts, so that directory exists here, owned by 10001, too — without
# it the fresh volume would be root's and /ready/artifacts would never answer 200.
#
# THE HEALTHCHECK IS LIVENESS, NOT READINESS (qits-3004): `qits-mirror-node probe` asks the daemon's
# own /live, 200 whenever the server answers. The two parts (git, artifacts) are ready independently,
# so a health meaning /ready would couple them; the runner probes /ready/git and /ready/artifacts
# itself before it routes each part. The binary's probe, not curl: the image carries no HTTP client
# of its own. The start period covers only the process coming up; Docker restarts nothing for an
# `unhealthy` container.
# The images cache (qits-3005) likewise: the runner mounts qits-system-runner-mirror-images-<id8> at
# /var/lib/qits-mirror-node-images, so it exists here owned by 10001 as well. It needs nothing else
# from the base — the binary's own HTTP client and server — and an images-only mirror never runs git;
# with git and artifacts both off, /live is answered on the image listener (probe asks it there).
FROM alpine:3.22 AS image
RUN apk add --no-cache git git-daemon \
 && test -x "$(git --exec-path)/git-http-backend" \
 && addgroup -S -g 10001 qits-mirror \
 && adduser -S -D -u 10001 -G qits-mirror -h /home/qits-mirror qits-mirror \
 && mkdir -p /var/lib/qits-mirror-node /var/lib/qits-mirror-node-artifacts \
      /var/lib/qits-mirror-node-images \
 && chown 10001:10001 /var/lib/qits-mirror-node /var/lib/qits-mirror-node-artifacts \
      /var/lib/qits-mirror-node-images \
 && chmod 750 /var/lib/qits-mirror-node /var/lib/qits-mirror-node-artifacts \
      /var/lib/qits-mirror-node-images
COPY --from=build /qits-build/mirror-node/target/qits-mirror-node /usr/local/bin/qits-mirror-node
ENV QITS_MIRROR_NODE_DATA_DIR=/var/lib/qits-mirror-node \
    QITS_MIRROR_NODE_IMAGES_DIR=/var/lib/qits-mirror-node-images
USER 10001:10001
WORKDIR /var/lib/qits-mirror-node
HEALTHCHECK --interval=15s --timeout=5s --start-period=20s --retries=2 \
  CMD ["/usr/local/bin/qits-mirror-node", "probe"]
ENTRYPOINT ["/usr/local/bin/qits-mirror-node"]
CMD []
