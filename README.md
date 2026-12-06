# qits-mirror-node-daemon

The **node mirror** (qits-3003): a per-target, read-only git mirror of every repository on the
platform. Workspaces, desks and agents on a target whose `gitMirror` option is on clone and fetch
from it instead of crossing the node's link to qits-githost; pushes keep going to githost.

Beside it, in the same binary and container, the **image cache** (qits-3005, "the mirror-mirror"): a
read-only OCI pull-through cache in front of the platform registry (`registry.qits.<d>`) and image
mirror (`mirror.qits.<d>`), for the node's BuildKit, on a target whose `imageMirror` option is on.
Image pushes keep going straight to the registry. Either kind runs alone or both together.

It is a static musl GraalVM native binary, `qits-mirror-node`, shipped as the OCI image
`registry.qits.<domain>/qits/qits-mirror-node:<version>`, and it shells out to the `git` CLI for
everything (qits-ci-daemon's `MirrorWorktree` style). Component `qits-mirror`, beside
qits-mirror-service, which caches npm, maven and OCI centrally; this is the per-node half.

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
commissioned for the target (idp kind `node-mirror` → `qits:agent`, no project claim, no refs) — and
from qits-3005 also `images`, `registryUrl` and `imageMirrorUrl`, the extension being on while
either kind is. The runner then:

1. starts `qits-system-runner-mirror-<id8>` from `image`, `--network host`, `--restart
   unless-stopped`, ~512 MiB, the state volume `qits-system-runner-mirror-state-<id8>` at
   `/var/lib/qits-mirror-node`, with the environment below — `QITS_MIRROR_NODE_BIND_ADDRESS` the
   lease network's gateway and `QITS_MIRROR_NODE_PORT=47380`. Host networking because the lease
   network is `enable_icc=false` (qits-2269): a sibling container on it could not be reached;
2. reads the container's Docker health — the image's `HEALTHCHECK` is `qits-mirror-node probe`, which
   is `/ready` — and probes `/ready` once from the lease network;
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

The runner routes leases on `/ready/git` (qits-3005), so an image cache that is not ready never
takes the git routing down; an images-only mirror leaves the routing file empty.

With `imageMirror` on, the same container also gets `QITS_MIRROR_NODE_IMAGES=true`, the registry and
image mirror urls, a second volume `qits-system-runner-mirror-images-<id8>` at
`/var/lib/qits-mirror-node-images`, and `QITS_MIRROR_NODE_IMAGES_BIND_ADDRESS` the **build
network's** gateway, port `47381` — buildkitd sits on that network and is the cache's only client.
The builder's toml then puts the cache first in each registry's `mirrors`, the current entry after
it:

```
[registry."registry.qits.<d>"]  mirrors = ["<buildgw>:47381/r"]
[registry."docker.io"]          mirrors = ["<buildgw>:47381/m/hub", "mirror.qits.<d>/hub"]
[registry."mirror.qits.<d>"]    mirrors = ["<buildgw>:47381/m"]
[registry."<buildgw>:47381"]    http = true
```

(and `quay.io` → `m/quay`, `registry.access.redhat.com` → `m/redhat` like `docker.io`). BuildKit
gives a mirror pull and resolve capability only, so pushes always go to the origin, and a mirror that
errors or is down falls through to the next entry: a broken cache degrades to today's path.

## Why the image cache sits in front of BuildKit, not dockerd

Lease images (workspace, desk, agent, ci-slot, this mirror) are already cached on the node by
dockerd: the runner pulls into the host's image store, never pulls what is present, and a new tag
moves only the layers that changed. A second cache there would hold every layer twice and save
nothing. buildkitd is different: its content store is separate and capped (`gcpolicy maxUsedSpace =
"20GB"`), every `FROM` resolves its manifest upstream on every build, and every layer it has evicted,
or never had because only dockerd held it, crosses the node's tunnel again. That is what the cache
keeps on the node.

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

## What the image cache does

- **Two upstreams by prefix.** `/v2/r/<name>/…` is `<registryUrl>/v2/<name>/…`;
  `/v2/m/<slug>/<name>/…` is `<imageMirrorUrl>/v2/<slug>/<name>/…`, any slug of `[a-z0-9-]+` (the
  platform mirror decides which exist: `hub`, `quay`, `redhat`). Names follow the OCI grammar,
  slashes included.
- **Content-addressed on disk.** Blobs, and manifests asked by digest, live at
  `<imagesDir>/blobs/sha256/<hex>` (a manifest with `<hex>.type` holding its media type), one file per
  digest whichever upstream or name asked for it. Once held they are served from disk with their
  `Content-Type`, `Content-Length` and `Docker-Content-Digest`, `HEAD` included, and upstream is not
  asked at all.
- **Verified on fill.** A fill streams upstream bytes into `<imagesDir>/tmp/` while hashing and is
  renamed into place only when its sha256 is the digest asked for; a mismatch is deleted, logged as a
  WARN and never stored. A blob over 1 MiB is teed: its first client gets the bytes as they arrive,
  so a large layer does not stall the build for the whole download, and a mismatch found at its end
  resets that connection (the client verifies too). A manifest or a smaller blob is filled first, and
  a mismatch is a `502`. Concurrent requests for one digest share one fill.
- **Tags are never stale.** A manifest asked by tag always asks upstream (`GET` or `HEAD`, the
  client's `Accept` forwarded); the body answered is stored under its digest and served. If upstream
  fails, the request fails: a tag is never answered from cache.
- **Errors pass through.** An upstream `404`, `401` or `5xx` is answered with the same status and an
  OCI error body, a connection failure with `502` — either way BuildKit falls through to its next
  mirror. No `WWW-Authenticate` is passed on.
- **Eviction.** Over `IMAGES_MAX_BYTES` the least-recently-read entries are evicted after each fill,
  never one being served or filled. The order is kept in memory and in the files' mtimes, so a
  restart rebuilds it from disk. Dropping what the platform's GC removed is qits-3020.
- **Upstream auth.** A `401` with `WWW-Authenticate: Bearer realm=…,service=…,scope=…` is answered
  with a `GET` of the realm (service and scope as query parameters) and HTTP Basic of the
  node-mirror client; the `token` (or `access_token`) is held per upstream host until shortly before
  `expires_in` (60 s when absent), and the request retried once. Redirects (a blob sent to its
  storage) are followed, without `Authorization` to any other host. Neither secret nor token is
  logged.

Every upstream fill logs one INFO line, `filled sha256:<hex> from <host> (<n> bytes in <t> ms)`, so a
live check can tell a hit (no line) from a fill.

## Endpoints

On `QITS_MIRROR_NODE_BIND_ADDRESS:QITS_MIRROR_NODE_PORT` while git is on, no authentication (it
listens only where every lease already holds a githost read credential):

| Request | Answer |
|---|---|
| `GET /git/<project>/<name>/info/refs?service=git-upload-pack` | the advertisement, via `git http-backend` |
| `POST /git/<project>/<name>/git-upload-pack` | the pack, via `git http-backend` |
| anything else under `/git/`, `git-receive-pack` included | `403` |
| a repository the mirror does not hold | `404` — never proxied to githost |
| `GET /ready/git` | `200` once every listed repository is held **and** the stream is connected, else `503` with the reason; `503` while git is off |
| `GET /ready/images` | `200` once the image listener is bound and the images directory writable, else `503`; `503` while images is off |
| `GET /ready` | `200` when every enabled kind is ready, else `503` naming each reason (git's first) |
| anything else | `403` |

`<project>` is the project's id or its slug; `<name>` with or without `.git`. The child runs with
`http.receivepack=false` and `uploadpack.allowFilter=true`, `GIT_PROTOCOL` passed from the
`Git-Protocol` header (protocol v2), gzip request bodies passed through as `HTTP_CONTENT_ENCODING`.
Both bodies stream; at most eight `http-backend` children run at once.

On `QITS_MIRROR_NODE_IMAGES_BIND_ADDRESS:QITS_MIRROR_NODE_IMAGES_PORT` while images is on, plain HTTP,
no authentication:

| Request | Answer |
|---|---|
| `GET`/`HEAD /v2/`, `/v2` | `200 {}` with `Docker-Distribution-API-Version: registry/2.0` |
| `GET`/`HEAD /v2/r/<name>/(manifests\|blobs)/<ref>` | the registry's, through the cache |
| `GET`/`HEAD /v2/m/<slug>/<name>/(manifests\|blobs)/<ref>` | the image mirror's, through the cache |
| any other method, `…/blobs/uploads/…`, `…/tags/list`, `/v2/_catalog` | `405` with an OCI error body |
| another prefix under `/v2/` | `404` |
| a bad name, or a blob ref that is not a sha256 digest | `400` |
| `/ready`, `/ready/git`, `/ready/images` | as above, **only while git is off** (otherwise they are the git listener's) |

## Environment

| Variable | Meaning |
|---|---|
| `QITS_MIRROR_NODE_GIT` | `true`/`false`: the git mirror runs; `true` when unset |
| `QITS_MIRROR_NODE_IMAGES` | `true`/`false`: the image cache runs; `false` when unset |
| `QITS_MIRROR_NODE_CLIENT_ID`, `QITS_MIRROR_NODE_CLIENT_SECRET` | the commissioned `node-mirror` client (required; images answers the registry's challenge with it too) |
| `QITS_MIRROR_NODE_TOKEN_URL` | `https://idp.qits.<d>/idp/token` (required) |
| `QITS_MIRROR_NODE_GITHOST_URL` | `https://githost.qits.<d>/git` (required while git is on) |
| `QITS_MIRROR_NODE_EVENTS_URL` | `https://events.qits.<d>` (required while git is on) |
| `QITS_MIRROR_NODE_PROJECTS_URL` | `https://projects.qits.<d>` (required while git is on) |
| `QITS_MIRROR_NODE_REGISTRY_URL` | `https://registry.qits.<d>` (required while images is on) |
| `QITS_MIRROR_NODE_IMAGE_MIRROR_URL` | `https://mirror.qits.<d>` (required while images is on) |
| `QITS_MIRROR_NODE_IMAGES_BIND_ADDRESS` | the image listener's one address; `0.0.0.0` when unset, the runner passes the build network's gateway |
| `QITS_MIRROR_NODE_IMAGES_PORT` | `47381` when unset |
| `QITS_MIRROR_NODE_IMAGES_DIR` | where the cache lives; `/var/lib/qits-mirror-node-images` |
| `QITS_MIRROR_NODE_IMAGES_MAX_BYTES` | the cache's cap; `21474836480` (20 GiB, buildkitd's own store cap) |
| `QITS_MIRROR_NODE_DATA_DIR` | where the mirrors live; `/var/lib/qits-mirror-node` |
| `QITS_MIRROR_NODE_BIND_ADDRESS` | the one address it listens on; `0.0.0.0` when unset |
| `QITS_MIRROR_NODE_PORT` | `8080` when unset; the runner passes `47380` |
| `QITS_MIRROR_NODE_AUDIENCE` | the token's audience; `qits-platform` |
| `QITS_MIRROR_NODE_SYNC_PARALLELISM` | clones and fetches at once; `2` |

A start with a required variable missing exits `2`, naming every one it lacks; so does a start with
neither kind on, or both on the same port. A port it cannot bind exits `1`. Nothing else ends it: a
refused listing, a failed clone and a dropped stream are retried, a failed image fill is answered.
With git off there is no git listener, no listing, no sync and no event stream.

## Commands

- `qits-mirror-node` — the daemon.
- `qits-mirror-node --version` — `qits-mirror-node <version>`, before Quarkus starts.
- `qits-mirror-node probe` — `GET http://<bind address, or 127.0.0.1 for 0.0.0.0>:<port>/ready` on
  the git listener while git is on, else on the image listener (`IMAGES_BIND_ADDRESS`/`IMAGES_PORT`);
  exit 0 on 200, 1 otherwise. The image's `HEALTHCHECK`, in all three configurations.

## Layout

```
pom.xml                      standalone root (Quarkus 3.40.1, Java 25)
mirror-node-image/           the pin jar eu.wohlben.qits:qits-mirror-node-image (MirrorNodeImage)
mirror-node/                 the binary: eu.wohlben.qits.mirrornode
docker/Dockerfile            native build → alpine + git + git-daemon, uid 10001, both state
                             directories, HEALTHCHECK
docker/Dockerfile.musl-builder   a copy of qits-ci-daemon's toolchain
.config/qits/release.yml     archetype daemon; publishes the docker artifact qits/qits-mirror-node,
                             then the pin jar
.config/qits/repository.yml  archetype DAEMON
```

No `deployments.yml`: nothing deploys this image. The runner starts it, and qits-system pins the tag
by depending on `qits-mirror-node-image` (qits-3010): the jar's version is the image's tag, so the
maintenance bump of that pom pin is what moves the image every gitMirror or imageMirror target runs.

## Building and testing

```
./mvnw -B -ntp verify
```

needs a JDK 25 and `git` with `http-backend` (Debian's `git`; Alpine's `git` plus `git-daemon`). The
suite runs real git against a stand-in platform — githost as `git http-backend` over bare
repositories, the listing, the token endpoint and the stream on one loopback port
(`MirrorNodeEndToEndTest`), and the image cache against a stand-in registry that challenges with a
Bearer realm (`ImageCacheEndToEndTest`, `StandInRegistry`). The image is two `docker build`s; see
`docker/Dockerfile`'s header.
