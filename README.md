# qits-mirror-node-daemon

The **node mirror** (qits-3003): a per-target, read-only git mirror of every repository on the
platform. Workspaces, desks and agents on a target whose `gitMirror` option is on clone and fetch
from it instead of crossing the node's link to qits-githost; pushes keep going to githost.

A second part, **artifacts** (qits-3004), makes the same container a read-only pull-through cache
of package reads — maven, npm and Go from qits-artifacts (`registry.qits.<d>`) and qits-mirror
(`mirror.qits.<d>`) — for builds, workspaces and CI steps on its node. Each part is switched on by
itself (`QITS_MIRROR_NODE_GIT`, `QITS_MIRROR_NODE_ARTIFACTS`); publishing never touches it.

It is a static musl GraalVM native binary, `qits-mirror-node`, shipped as the OCI image
`registry.qits.<domain>/qits/qits-mirror-node:<version>`, and it shells out to the `git` CLI for
everything (qits-ci-daemon's `MirrorWorktree` style). Component `qits-mirror`, beside
qits-mirror-service, which caches npm, maven and OCI centrally; this is the per-node git half.

## Why it exists

Fresh workspaces on ws-proof could not provision because the estate clone from githost outlasted
the deadline (qits-3001): one `git-upload-pack` of qits-landing-app took 227 s one evening and
27.4 min the next morning. githost (JGit DFS) never GCs, writes no bitmaps, speaks protocol v0 only
and advertises no `filter` (qits-3009). Every fresh slot pulled the whole estate again, and a second
workspace on the same node pulled it again. The mirror is plain git on local disk: it is cloned once
per node, kept current by push events, repacked with a bitmap, and serves protocol v2 and partial
clones through `git http-backend`.

## How the runner uses it

qits-system hands the runner, in its ack, a `nodeMirror` extension: `{git: false}`, or `{git: true,
image, clientId, clientSecret, tokenUrl, githostUrl, eventsUrl, projectsUrl}` with the client
commissioned for the target (idp kind `node-mirror` → `qits:agent`, no project claim, no refs). The
runner then:

1. starts `qits-system-runner-mirror-<id8>` from `image`, `--network host`, `--restart
   unless-stopped`, ~512 MiB, the state volume `qits-system-runner-mirror-state-<id8>` at
   `/var/lib/qits-mirror-node`, with the environment below — `QITS_MIRROR_NODE_BIND_ADDRESS` the
   lease network's gateway and `QITS_MIRROR_NODE_PORT=47380`. Host networking because the lease
   network is `enable_icc=false` (qits-2269): a sibling container on it could not be reached;
2. reads the container's Docker health — the image's `HEALTHCHECK` is `qits-mirror-node probe`, which
   is `/live`: the server answers, whatever either part's readiness — and probes `/ready/git` (and
   `/ready/artifacts` for the artifacts part, below) from the lease network before routing each part;
3. while both say yes, writes `/run/qits-node/gitconfig` (mounted read-only into WORKSPACE, DESK and
   AGENT leases, included from the workspace image's `/etc/qits-gitconfig`):

   ```
   [url "http://<gateway>:47380/git/"]
   	insteadOf = https://githost.qits.<domain>/git/
   [url "https://githost.qits.<domain>/git/"]
   	pushInsteadOf = https://githost.qits.<domain>/git/
   ```

   and otherwise an empty file, which sends every lease back to githost within one tick.

Git prefers `pushInsteadOf` for pushes, so pushes stay on githost. No credential is ever sent to the
mirror: the workspace's credential helper answers only githost's host.

## What it does

- **Initial sync.** Reads every repository of every project from qits-projects (`GET
  /projects/api/projects`, then `GET /projects/api/projects/{id}/repositories` — the doors `qits
  projects list` and `qits repositories list --project` call) and `git clone --mirror`s each from
  `<githostUrl>/<projectId>/<name>` into `<dataDir>/<projectId>/<name>.git`, two at a time. A clone
  lands in a hidden sibling and is renamed into place, so a restart resumes: finished mirrors are
  fetched, unfinished ones swept and cloned again. Each fresh clone gets one `repack -a -d -b`, so
  it serves with a bitmap. A failed clone is retried after 30 s, doubling to 5 min.
- **Fresh by push, never by timer.** Follows `GET <eventsUrl>/events/api/stream?names=SCMPublishCommit,
  SCMPublishTag,SCMDeleteBranch,SCMDeleteTag` (qits checkout-daemon's client, ported: backoff 1 → 30 s,
  60 s of silence is a drop). Each event fetches its repository (`git fetch --prune <upstream>
  '+refs/*:refs/*'`), coalesced per repository — one in flight, one pending. The event is resolved by
  `repoId` (`projectId`/`repoName` are null for a push to the id-addressed URL); a repository the
  listing does not name re-reads the listing and clones what is new. **The stream never replays**, so
  every (re)connect re-reads the listing and fetches every repository.
- **The bearer.** `client_credentials` at `tokenUrl` with `client_secret_post` and `audience=qits-platform`
  (qits-runner-toolkit's `Bearer`), held in memory and minted again a minute before expiry. git gets it
  only as `http.<githostUrl>/.extraHeader` through `GIT_CONFIG_COUNT` in its environment — never in an
  argv, never in a mirror's config. Every git child runs with `GIT_TERMINAL_PROMPT=0` and
  `GIT_HTTP_LOW_SPEED_LIMIT=1000`/`GIT_HTTP_LOW_SPEED_TIME=300` (qits-workspace-daemon's `Provisioner`).
- **Archived repositories.** The listing does not carry `repository.archived` (it lives in each
  repository's own `repository.yml`), so every listed repository is mirrored. That costs disk, never
  correctness.

Every clone and fetch is logged with its duration, and every served `git-upload-pack` POST too.

## The artifacts part (qits-3004)

On only with `QITS_MIRROR_NODE_ARTIFACTS=true`. The runner then points a node's leases at it
(`/run/qits-node/artifacts.env` for workspace, desk and agent leases; the five plain URL variables of
a CI lease), e.g. `QITS_MAVEN_REPOSITORY_URL=http://<gw>:47380/artifacts/registry/artifacts/maven/maven`.

- **Verbatim forwarding.** `/artifacts/registry/<path>?<query>` is asked as `<REGISTRY_URL>/<path>?<query>`,
  `/artifacts/mirror/<path>?<query>` as `<MIRROR_URL>/<path>?<query>`, with the commissioned
  `node-mirror` client's bearer (the same `Bearer` git uses). One prefix covers every kind and
  repository under that host. A lease's own `Authorization` header (Maven settings send one) is never
  read: never forwarded, never logged.
- **Only immutable files are cached**, and only from an upstream `200` to a GET
  (`ArtifactPaths`): Maven release and timestamped-snapshot files with their
  `.sha1`/`.md5`/`.sha256`/`.sha512`/`.asc`, npm tarballs (`…/-/<file>.tgz`), Go `@v/<version>.info|.mod|.zip`.
  Everything else is forwarded every time: `maven-metadata.xml` and its checksums, files named
  `-SNAPSHOT`, npm packuments, Go `@v/list`, `@latest` and `sumdb/…`, any path with a query or a `%`,
  anything unrecognised, and every non-200 answer. HEAD is answered from the cache on a hit and
  forwarded otherwise.
- **Store**: `<ARTIFACTS_DIR>/registry/<path>` and `<ARTIFACTS_DIR>/mirror/<path>`, each file's
  `Content-Type` in `<ARTIFACTS_DIR>/.content-types/<part>/<path>`. A miss is downloaded once (every
  request for the same path meanwhile waits for that download) to a hidden temporary file in the same
  directory, checked against `Content-Length`, renamed into place, and then served from disk.
  Nothing is ever evicted; a reset of the option drops the volume.
- **npm packuments**: every `dist.tarball` on `REGISTRY_URL/` or `MIRROR_URL/` in a forwarded JSON
  200 is rewritten to `http://<the request's Host>/artifacts/registry/` resp. `/artifacts/mirror/`,
  the rest of the url kept and `Content-Length` recomputed, so tarballs come through the cache.
  Bodies over 32 MiB are passed through unmodified (two at most are buffered at once).
- **Upstream down**: a hit is served regardless; a miss or a forwarded path answers `502`. Connect,
  first byte and every idle gap in a body are each bounded by 30 s.
- **Paths**: `..` and `.` (also `%2e`-encoded), empty segments (an absolute path), a backslash, `%5C`,
  `%00` and an encoded slash are `400` — except npm's scoped name `@scope%2Fname`, which npm and pnpm
  send for every scoped packument and which, holding a `%`, is never cached.

## Endpoints

On `QITS_MIRROR_NODE_BIND_ADDRESS:QITS_MIRROR_NODE_PORT`, no authentication (it listens only where
every lease already holds a githost read credential):

| Request | Answer |
|---|---|
| `GET /git/<project>/<name>/info/refs?service=git-upload-pack` | the advertisement, via `git http-backend` |
| `POST /git/<project>/<name>/git-upload-pack` | the pack, via `git http-backend` |
| anything else under `/git/`, `git-receive-pack` included | `403` (`404` while git is off) |
| a repository the mirror does not hold | `404` — never proxied to githost |
| `GET\|HEAD /artifacts/registry/<path>`, `/artifacts/mirror/<path>` | the artifacts part, above; `404` while it is off |
| any other method under `/artifacts/` | `405` |
| `GET /live` | `200` whenever the server answers, whatever any part's readiness — the image's `HEALTHCHECK` (`probe`), so the two parts are never coupled through the container's health |
| `GET /ready` | `200` once every part that is on is ready, else `503` with the reasons. With only git on, exactly what it always meant |
| `GET /ready/git` | `200` once every listed repository is held **and** the stream is connected; `503` with the reason, or while git is off |
| `GET /ready/artifacts` | `200` once the part is on, its directory is writable and a token has been obtained; `503` otherwise |
| anything else | `403` |

`<project>` is the project's id or its slug; `<name>` with or without `.git`. The child runs with
`http.receivepack=false` and `uploadpack.allowFilter=true`, `GIT_PROTOCOL` passed from the
`Git-Protocol` header (protocol v2), gzip request bodies passed through as `HTTP_CONTENT_ENCODING`.
Both bodies stream; at most eight `http-backend` children run at once.

## Environment

| Variable | Meaning |
|---|---|
| `QITS_MIRROR_NODE_CLIENT_ID`, `QITS_MIRROR_NODE_CLIENT_SECRET` | the commissioned `node-mirror` client (required) |
| `QITS_MIRROR_NODE_TOKEN_URL` | `https://idp.qits.<d>/idp/token` (required) |
| `QITS_MIRROR_NODE_GIT` | the git part; `true` when unset |
| `QITS_MIRROR_NODE_ARTIFACTS` | the artifacts part; `false` when unset |
| `QITS_MIRROR_NODE_GITHOST_URL` | `https://githost.qits.<d>/git` (required while git is on) |
| `QITS_MIRROR_NODE_EVENTS_URL` | `https://events.qits.<d>` (required while git is on) |
| `QITS_MIRROR_NODE_PROJECTS_URL` | `https://projects.qits.<d>` (required while git is on) |
| `QITS_MIRROR_NODE_REGISTRY_URL` | `https://registry.qits.<d>` (required while artifacts is on) |
| `QITS_MIRROR_NODE_MIRROR_URL` | `https://mirror.qits.<d>` (required while artifacts is on) |
| `QITS_MIRROR_NODE_ARTIFACTS_DIR` | the artifacts cache; `/var/lib/qits-mirror-node-artifacts` (the runner's volume `qits-system-runner-mirror-artifacts-<id8>`) |
| `QITS_MIRROR_NODE_DATA_DIR` | where the mirrors live; `/var/lib/qits-mirror-node` |
| `QITS_MIRROR_NODE_BIND_ADDRESS` | the one address it listens on; `0.0.0.0` when unset |
| `QITS_MIRROR_NODE_PORT` | `8080` when unset; the runner passes `47380` |
| `QITS_MIRROR_NODE_AUDIENCE` | the token's audience; `qits-platform` |
| `QITS_MIRROR_NODE_SYNC_PARALLELISM` | clones and fetches at once; `2` |

A start with a required variable missing exits `2`, naming every one it lacks; so does a flag that
is not `true`/`false`, both parts off, or a directory it cannot create. With git off, no git store,
sync or event stream runs at all. A port it cannot bind
exits `1`. Nothing else ends it: a refused listing, a failed clone and a dropped stream are retried.

## Commands

- `qits-mirror-node` — the daemon.
- `qits-mirror-node --version` — `qits-mirror-node <version>`, before Quarkus starts.
- `qits-mirror-node probe` — `GET http://<bind address, or 127.0.0.1 for 0.0.0.0>:<port>/live`; exit 0
  on 200, 1 otherwise. The image's `HEALTHCHECK`.

## Layout

```
pom.xml                      standalone root (Quarkus 3.40.1, Java 25)
mirror-node-image/           the pin jar eu.wohlben.qits:qits-mirror-node-image (MirrorNodeImage)
mirror-node/                 the binary: eu.wohlben.qits.mirrornode
docker/Dockerfile            native build → alpine + git + git-daemon, uid 10001, HEALTHCHECK
docker/Dockerfile.musl-builder   a copy of qits-ci-daemon's toolchain
.config/qits/release.yml     archetype daemon; publishes the docker artifact qits/qits-mirror-node,
                             then the pin jar
.config/qits/repository.yml  archetype DAEMON
```

No `deployments.yml`: nothing deploys this image. The runner starts it, and qits-system pins the tag
by depending on `qits-mirror-node-image` (qits-3010): the jar's version is the image's tag, so the
maintenance bump of that pom pin is what moves the image every gitMirror target runs.

## Building and testing

```
./mvnw -B -ntp verify
```

needs a JDK 25 and `git` with `http-backend` (Debian's `git`; Alpine's `git` plus `git-daemon`). The
suite runs real git against a stand-in platform — githost as `git http-backend` over bare
repositories, the listing, the token endpoint and the stream on one loopback port
(`MirrorNodeEndToEndTest`). The image is two `docker build`s; see `docker/Dockerfile`'s header.
