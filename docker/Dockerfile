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
# The toolchain is the `tarballs` and `toolchain` stages below (qits-3883; it was
# docker/Dockerfile.musl-builder). `build` starts FROM ${BUILDER_IMAGE}, which names the `toolchain`
# stage by default, so one file builds everything and a toolchain edit reaches the image.
#
# A developer's build is one line and needs the platform's maven repository (see below and the
# toolchain section):
#
#     docker build -t qits-mirror-node:dev -f docker/Dockerfile .
#
# (`--target binary --output type=local,dest=out` instead of `-t` for the file alone. A host
# `./mvnw package -Dnative` runs in a container from `qits/graalvmce-musl-builder:jdk-25`
# (application.properties); `--target toolchain -t qits/graalvmce-musl-builder:jdk-25` builds it.)
#
# --- the toolchain: stages `tarballs` and `toolchain` (qits-3883) ----------------------------------
# Until qits-3883 this was docker/Dockerfile.musl-builder, a copy of qits-ci-daemon's, built and
# pushed as an image of its own and named by BUILDER_IMAGE. The release's image lease forced
# `graalvmce-musl-builder:jdk-25`, a tag nothing built any more, so an edit to that file never
# reached the image. Folded in here, as qits-platform-access-monorepo's docker/Dockerfile has it: the
# build stage starts FROM the `toolchain` stage, nothing is pushed, and BuildKit's layer cache makes
# the two stages a cache hit after the first build. A toolchain edit is an edit of this file and
# reaches the next image.
#
# GraalVM native-image plus a musl toolchain and a musl-built zlib.
#
# WHY GraalVM CE AND NOT MANDREL (quay.io/quarkus/ubi9-quarkus-mandrel-builder-image:jdk-25, which
# qits-workspace-daemon uses). Read this before "harmonizing" the two:
#
#  1. Mandrel ships static JDK libraries for glibc only — /opt/mandrel/lib/static/linux-amd64/glibc
#     and nothing beside it. A `--libc=musl` build dies at [1/8] Initializing in about two seconds:
#
#         Error: Building images on LINUX_AMD64 (target libc: musl) is not supported on your
#         platform. Missing libraries: java, nio, net
#         (search path: /opt/mandrel/lib/static/linux-amd64/musl)
#
#     Nothing is installable after the fact: libjava.a/libnio.a/libnet.a for musl are part of the
#     JDK distribution, and Mandrel omits them. GraalVM CE ships both flavours, which is the whole
#     reason the base differs.
#  2. Neither image carries a musl *toolchain* — no musl-gcc, no libc.a, no libz.a — and quay
#     publishes no musl-flavoured tag for any Quarkus builder image, Mandrel or CE. So the toolchain
#     half is added here, from GraalVM's own documented static-image recipe.
#
# The alternative is shipping a glibc-linked binary, which does not execute at all on an
# alpine-family image — and this image is `alpine:*`. The static musl binary costs about 5% in size
# over the glibc-dynamic one.
#
# `registry.qits.${QITS_DOMAIN}/quay/…` (TOOLCHAIN_BASE) is qits-artifacts' pull-through mirror of
# quay.io. The tag is upstream's, unchanged — the mirror revalidates it, so `jdk-25` still moves when
# quay moves it.
#
# WHERE THE TWO TARBALLS COME FROM. The platform's own maven repository, not the internet: the
# upstream bytes, uploaded once and unmodified under `eu.wohlben.qits.toolchain`:
#
#   x86_64-linux-musl-native.tgz  89080066 B  sha256 eb1db6f0f3c2bdbdbfb993d7ef7e2eeef82ac1259f6a6e1757c33a97dbcef3ad
#                                 from https://more.musl.cc/11.2.1/x86_64-linux-musl/
#   zlib-1.3.1.tar.gz              1512791 B  sha256 9a93b2b7dfdac77ceba5a558a580e74667dd6fede4585b91eefb60f03b72df23
#                                 from the GitHub release, not zlib.net, which 404s old versions as
#                                 soon as a new one lands
#
# THE URL IS `<maven root>/<path>`, AND THE ROOT IS THE INJECTED ONE WHEN THERE IS ONE. The release's
# image lease (qits-release, an IMAGE_BUILD lease) passes no secret at all and injects
# QITS_MAVEN_REPOSITORY_URL, the node mirror's unauthenticated hosted Maven
# (`http://<gateway>:47380/artifacts/registry/artifacts/maven/maven`). `registry.qits.<domain>`
# answers 401 anonymously, so that injected root is the only one such a build can read. A hand build
# that passes no QITS_MAVEN_REPOSITORY_URL falls back to `https://registry.qits.${QITS_DOMAIN}/…`,
# which needs a credential: BuildKit's HTTP source sends `Authorization: Bearer <value>` from a
# session secret named `HTTP_AUTH_TOKEN_<host>` when one is passed
# (`--secret id=HTTP_AUTH_TOKEN_registry.qits.<domain>,env=QITS_TOKEN`), and nothing otherwise. Or
# pass MUSL_URL and ZLIB_URL outright, the upstream URLs above for a dev machine off the platform:
#
#   docker build -f docker/Dockerfile \
#     --build-arg TOOLCHAIN_BASE=quay.io/quarkus/ubi10-quarkus-graalvmce-builder-image:jdk-25 \
#     --build-arg MUSL_URL=https://more.musl.cc/11.2.1/x86_64-linux-musl/x86_64-linux-musl-native.tgz \
#     --build-arg ZLIB_URL=https://github.com/madler/zlib/releases/download/v1.3.1/zlib-1.3.1.tar.gz .
#
# THE FETCH IS AN `ADD` IN A `scratch` STAGE, and that is the load-bearing part. BuildKit resolves an
# `ADD <url>` itself, in buildkitd's own network context — where the `FROM` lines resolve and where
# an image lease's RUN steps reach the node mirror — and caches it by URL and ETag. The stage is
# `scratch` because nothing runs in it, and the tarballs reach the toolchain stage as a bind mount
# rather than a COPY, so 90 MB of tarball never becomes a layer. The root is chosen by the ARG
# defaults below (`${QITS_MAVEN_REPOSITORY_URL:-…}`), so no RUN, no curl and no second base image is
# needed to choose it.
#
# The domain, the injected root and the derived URLs are global, above the first FROM, so the FROM
# lines and the `tarballs` stage can read them; a stage that reads one names it again.
ARG QITS_DOMAIN=wohlben.eu
ARG QITS_MAVEN_REPOSITORY_URL=
ARG TOOLCHAIN_MAVEN_ROOT=${QITS_MAVEN_REPOSITORY_URL:-https://registry.qits.${QITS_DOMAIN}/artifacts/maven/maven}
ARG MUSL_URL=${TOOLCHAIN_MAVEN_ROOT}/eu/wohlben/qits/toolchain/x86_64-linux-musl-native/11.2.1/x86_64-linux-musl-native-11.2.1.tgz
ARG ZLIB_URL=${TOOLCHAIN_MAVEN_ROOT}/eu/wohlben/qits/toolchain/zlib/1.3.1/zlib-1.3.1.tar.gz
ARG TOOLCHAIN_BASE=registry.qits.${QITS_DOMAIN}/quay/quarkus/ubi10-quarkus-graalvmce-builder-image:jdk-25
# A stage name by default. An image name instead (a prebuilt toolchain) skips the two stages.
ARG BUILDER_IMAGE=toolchain

FROM scratch AS tarballs
ARG MUSL_URL
ARG ZLIB_URL
ADD $MUSL_URL /musl.tgz
ADD $ZLIB_URL /zlib.tar.gz

FROM ${TOOLCHAIN_BASE} AS toolchain
USER root

RUN --mount=type=bind,from=tarballs,target=/tarballs \
    mkdir -p /opt/musl \
 && tar -xzf /tarballs/musl.tgz -C /opt/musl --strip-components=1 \
 && /opt/musl/bin/x86_64-linux-musl-gcc --version

# native-image with --libc=musl invokes `x86_64-linux-musl-gcc`, so that name must be on PATH — but
# ONLY that name. Putting /opt/musl/bin itself on PATH also shadows the system `gcc`, and then any
# *glibc* native build in the same image dies in native-image's C query step with a wall of
# "'LC_ADDRESS' undeclared / 'LM_ID_BASE' undeclared" (musl has no glibc-only locale categories and
# no dlmopen namespace macros). A shim directory holding just the target-prefixed symlinks keeps the
# system gcc the default.
RUN mkdir -p /opt/musl-shim \
 && for f in /opt/musl/bin/x86_64-linux-musl-*; do ln -s "$f" "/opt/musl-shim/$(basename "$f")"; done
ENV PATH=/opt/musl-shim:$PATH

# native-image links `-lz`, so zlib has to exist for the musl target too — compiled against the
# toolchain above and installed into the same prefix.
RUN --mount=type=bind,from=tarballs,target=/tarballs \
    mkdir -p /tmp/zlib \
 && tar -xzf /tarballs/zlib.tar.gz -C /tmp/zlib --strip-components=1 \
 && cd /tmp/zlib \
 && CC=/opt/musl/bin/x86_64-linux-musl-gcc ./configure --static --prefix=/opt/musl \
 && make -j"$(nproc)" && make install \
 && rm -rf /tmp/zlib

# Back to the unprivileged user the base image runs the build as.
USER 1001


# --- stage `build`: the musl native compile -------------------------------------------------------
# USER root because the base image ends on 1001 and the checkout arrives owned by root.
FROM ${BUILDER_IMAGE} AS build
USER root
WORKDIR /qits-build

# The whole reactor; `.dockerignore` keeps target/ and out/ out of the context.
COPY . .

# Maven Central through qits-artifacts' cache, https://registry.qits.$QITS_DOMAIN/artifacts/maven/central,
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
    export QITS_MAVEN_CENTRAL_URL="${QITS_MAVEN_CENTRAL_URL:-https://registry.qits.$QITS_DOMAIN/artifacts/maven/central}"; \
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
