# qits-mirror-node-daemon

The **node mirror** (qits-3003): a per-target, read-only git mirror of every repository on the
platform. Workspaces, desks and agents on a target whose `gitMirror` option is on clone and fetch
from it instead of crossing the node's link to qits-githost; pushes keep going to githost.

A second part, **artifacts** (qits-3004), makes the same container a read-only pull-through cache
of package reads (maven, npm and Go) and of the picture baselines of web app releases, all from
qits-artifacts (`registry.qits.<d>`), for builds, workspaces and CI steps on its node. Each part is switched on by
itself (`QITS_MIRROR_NODE_GIT`, `QITS_MIRROR_NODE_ARTIFACTS`); publishing never touches it.

A third part, **images** (qits-3005, "the mirror-mirror"), is a read-only OCI pull-through cache in
front of the same host for the node's BuildKit, on a listener of its own
(`QITS_MIRROR_NODE_IMAGES`). Image pushes keep going straight to the registry.

It is a static musl GraalVM native binary, `qits-mirror-node`, shipped as the OCI image
`registry.qits.<domain>/qits/qits-mirror-node:<version>`, and it shells out to the `git` CLI for
everything (qits-ci-daemon's `MirrorWorktree` style). Component `qits-mirror`.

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
from qits-3005 also `images` and `registryUrl`, the extension being on while
any part is. The runner then:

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

The runner routes each part on its own `/ready/<part>`, so an image cache that is not ready never
takes the git routing down; an images-only mirror leaves the git routing file empty.

With `imageMirror` on, the same container also gets `QITS_MIRROR_NODE_IMAGES=true`, the registry
url, a second volume `qits-system-runner-mirror-images-<id8>` at
`/var/lib/qits-mirror-node-images`, and `QITS_MIRROR_NODE_IMAGES_BIND_ADDRESS` the **build
network's** gateway, port `47381` — buildkitd sits on that network and is the cache's only client.
The builder's toml then puts the cache first in each registry's `mirrors`, the current entry after
it:

```
[registry."registry.qits.<d>"]  mirrors = ["<buildgw>:47381/r"]
[registry."docker.io"]          mirrors = ["<buildgw>:47381/r/hub", "registry.qits.<d>/hub"]
[registry."<buildgw>:47381"]    http = true
```

(and `quay.io` → `r/quay`, `registry.access.redhat.com` → `r/redhat` like `docker.io`). BuildKit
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

- **Initial sync.** Reads every project from qits-projects (`GET /projects/api/projects`), then
  each project's repositories from the githost (`GET /githost/api/projects/{slug}/repositories`, at
  `QITS_MIRROR_NODE_GITHOST_URL` without its `/git`; qits-3387, qits-4947. The githost answers a slug
  it does not hold with an empty list, so an empty answer is asked again by the project's id), and
  `git clone --mirror`s each from
  `<githostUrl>/<projectId>/<name>` into `<dataDir>/<projectId>/<name>.git`, two at a time. A clone
  lands in a hidden sibling and is renamed into place, so a restart resumes: unfinished ones are
  swept and cloned again, and finished mirrors are fetched once the event stream connects. Each
  fresh clone gets one `repack -a -d -b`, so it serves with a bitmap. A failed clone is retried after 30 s, doubling to 5 min.
- **Fresh by push, never by timer.** Follows `GET <eventsUrl>/events/api/stream?names=SCMPublishCommit,
  SCMPublishTag,SCMDeleteBranch,SCMDeleteTag,RepositoryArchived,RepositoryUnarchived,
  RepositoryRenamed,RepositoryDeleted` (qits checkout-daemon's client, ported: backoff 1 → 30 s,
  60 s of silence is a drop). Each event fetches its repository (`git fetch --prune <upstream>
  '+refs/*:refs/*'`), coalesced per repository — one in flight, one pending. The event is resolved by
  `repoId` (`projectId`/`repoName` are null for a push to the id-addressed URL); a repository the
  listing does not name re-reads the listing and clones what is new. **A lifecycle event** (an
  archive, a restore — which sends `RepositoryArchived` too — a rename or a delete) always re-reads
  the listing, clones the names not held and removes the mirrors the listing no longer names: an
  archived repository is never pushed to, so its new `archived_<name>` would otherwise 404 until a
  restart. **The stream never replays**, so
  every (re)connect re-reads the listing and fetches every repository.
- **Deleted repositories are removed** (qits-3020). githost sends `RepositoryDeleted` for one, but a node may be
  offline when it happens, so the listing stays the authority: after every listing the node removes each `<projectId>/<name>.git` the listing no longer names,
  and a project directory left empty — but only where the listing was whole: a project whose
  repository listing skipped a row keeps everything, and a project the projects listing does not
  name is removed only when that listing skipped no row. A failed listing removes nothing (it is
  read again until it answers). The removal is queued in the repository's own slot, so it waits for
  a running clone or fetch of it. Each removal is logged at INFO with project and repository.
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
  with the commissioned
  `node-mirror` client's bearer (the same `Bearer` git uses). One prefix covers every kind and
  repository under that host. A lease's own `Authorization` header (Maven settings send one) is never
  read: never forwarded, never logged.
- **Only immutable files are cached**, and only from an upstream `200` to a GET
  (`ArtifactPaths`): Maven release and timestamped-snapshot files with their
  `.sha1`/`.md5`/`.sha256`/`.sha512`/`.asc`, npm tarballs (`…/-/<file>.tgz`), Go `@v/<version>.info|.mod|.zip` for a canonical
  version only (`vX.Y.Z`, pre-release and `+incompatible` allowed, as go escapes it; qits-3308),
  and picture baselines, `…/artifacts/api/repositories/ci-baselines/blobs/<sha256>` (qits-5367), which
  are kept only when their bytes have that sha256, in the capped `mirror/`. No other blob repository is
  cached: their files may be large and are read once.
  Everything else is forwarded every time: `maven-metadata.xml` and its checksums, files named
  `-SNAPSHOT`, npm packuments, Go `@v/list`, `@latest`, `@v/<query>.info` (a branch, a commit or
  any other non-canonical version, whose answer moves) and `sumdb/…`, any path with a query or a `%`,
  anything unrecognised, and every non-200 answer. HEAD is answered from the cache on a hit and
  forwarded otherwise.
- **PyPI and Hugging Face** (qits-4723), `/artifacts/registry/artifacts/pypi/…` and
  `…/artifacts/huggingface/…`, are only relayed: never cached, no body rewritten, streamed as it
  arrives, `Range` and `If-Range` forwarded. On every other path a `Range` is ignored and the whole
  file answered. A `Link` to a page on `REGISTRY_URL`, or to an absolute path, is pointed at the mirror.
- **Go** (qits-3308): a routed CI lease's `GOPROXY` is
  `http://<gw>:47380/artifacts/registry/artifacts/go/go,http://<gw>:47380/artifacts/registry/artifacts/go/golang,off`.
  go takes a plain `http` proxy without `GOINSECURE` and sends no credential over http, so a lease
  sends none here. go asks the hosted path first for every file and falls through only on 404 or
  410. A 502 (upstream down on a miss) stops go, as it stops Maven and npm.
- **Hosted Go lookups outside the platform prefix** (qits-3357): qits-artifacts holds only modules
  under `qits.<d>/`. With `QITS_MIRROR_NODE_GO_MODULE_PREFIX` set, a lookup on
  `/artifacts/registry/artifacts/go/<repository>/<module>/` (`@v/list`, `@latest`, `@v/<x>.info|.mod|.zip`)
  for a module outside it is answered `404` (`text/plain`) by the node, without asking the platform;
  go then falls through to the proxy path. The module is compared unescaped (`!x` is `X`), equal
  to the prefix or under it at a `/`. A module under the prefix, `sumdb/…`, a path with a `%` or an
  escaping go never writes, and everything else under `/artifacts/registry/` are forwarded as
  before. Unset, every lookup is forwarded: the prefix is never derived from a host name.
- **Store**: `<ARTIFACTS_DIR>/registry/<path>` and `<ARTIFACTS_DIR>/mirror/<path>`, each file's
  `Content-Type` in `<ARTIFACTS_DIR>/.content-types/<part>/<path>`. A miss is downloaded once (every
  request for the same path meanwhile waits for that download) to a hidden temporary file in the same
  directory, checked against `Content-Length`, renamed into place, and then served from disk.
- **The mirror part is capped** (qits-3672). `mirror/` (the picture baselines, which
  qits-artifacts never deletes; before qits-mirror was retired also Maven Central, npmjs and the Go proxy) is never
  inventoried, so it is bounded locally: over `QITS_MIRROR_NODE_ARTIFACTS_MIRROR_MAX_BYTES` (20 GiB)
  the least recently read files are deleted, with their content types, until it holds 90 % of the
  cap — never a file being served or filled. Last read is the file's mtime, moved forward by a hit
  (at most once per ten minutes per file; atime is not kept on a `noatime` mount). The part is walked
  at start, every hour, and right after a fill takes it past the cap; a trim that evicted logs one
  INFO line `artifacts: the mirror part held … evicted <n> least-recently-read files (<b> bytes)`.
  `registry/` is never trimmed by size, only by the inventory sync; a reset of the option drops the
  volume.
- **npm packuments**: every `dist.tarball` on `REGISTRY_URL/` in a forwarded JSON
  200 (PyPI and Hugging Face excepted) is rewritten to
  `http://<the request's Host>/artifacts/registry/`,
  the rest of the url kept and `Content-Length` recomputed, so tarballs come through the cache.
  Bodies over 32 MiB are passed through unmodified (two at most are buffered at once).
- **npm lockfile paths** (qits-3294): `npm ci` fetches every tarball from the lockfile's `resolved`
  url, which names `registry.qits`; lockfiles keep that name. A routed lease
  sets npm's `replace-registry-host=always`, which moves every such url onto the default registry's
  host — the `@qits` scope's too — and keeps the lockfile's path: older npm swaps only the host
  (`/artifacts/npm/…`), npm 11 also puts the path under the registry's own path
  (`/artifacts/registry/artifacts/npm/npmjs/artifacts/npm/…`). Both shapes
  are answered from `REGISTRY_URL`
  under the same store key as the prefixed route, so a
  tarball cached by either is served to both. pnpm needs none of it: its lockfile holds no urls.
- **Upstream down**: a hit is served regardless; a miss or a forwarded path answers `502`. Connect,
  first byte and every idle gap in a body are each bounded by 30 s.
- **Paths**: `..` and `.` (also `%2e`-encoded), empty segments (an absolute path; PyPI and
  Hugging Face paths may end in a slash), a backslash, `%5C`,
  `%00` and an encoded slash are `400` — except npm's scoped name `@scope%2Fname`, which npm and pnpm
  send for every scoped packument and which, holding a `%`, is never cached.

## The images part (qits-3005)

On only with `QITS_MIRROR_NODE_IMAGES=true`, on its own listener (below).


- **Single upstream under `/v2/r/`.** `/v2/r/<name>/…` is `<registryUrl>/v2/<name>/…`,
  serving both hosted repositories and pull-through proxy slugs (`hub`, `quay`, `redhat`).
  Names follow the OCI grammar, slashes included.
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
- **A dropped upstream is waited for (qits-4731); other errors pass through.** A connection failure
  (refused, reset, timed out, closed before its headers) or a `502`, `503` or `504` from the registry
  or its token realm is retried — the whole exchange, token included — with a backoff of 500 ms
  doubling to at most 5 s, for up to 30 s; only then is it answered, with the last status or `502`
  for a connection failure. The tunnel to the edge resets for a few seconds whenever the gateway is
  rolled out stop-first, and BuildKit's fall-through to the origin rides the same tunnel, so passing
  the first failure on failed every image build on the node. Every other refusal — `404`, `403`,
  `429`, `500`, a `401` after its one re-mint — is answered at once with the same status and an OCI
  error body, and BuildKit falls through to its next mirror. A tag is still never answered from
  cache, a body that breaks after its headers is not retried, and no `WWW-Authenticate` is passed on.
  Each retry logs an INFO line and giving up a WARN, naming the method, host and attempt.
- **Eviction.** Over `IMAGES_MAX_BYTES` the least-recently-read entries are evicted after each fill,
  never one being served or filled. The order is kept in memory and in the files' mtimes, so a
  restart rebuilds it from disk. Dropping what the platform's GC removed is the inventory sync, below.
- **Upstream auth.** A `401` with `WWW-Authenticate: Bearer realm=…,service=…,scope=…` is answered
  with a `GET` of the realm (service and scope as query parameters) and HTTP Basic of the
  node-mirror client; the `token` (or `access_token`) is held per upstream host until shortly before
  `expires_in` (60 s when absent), and the request retried once. Redirects (a blob sent to its
  storage) are followed, without `Authorization` to any other host. Neither secret nor token is
  logged.

Every upstream fill logs one INFO line, `filled sha256:<hex> from <host> (<n> bytes in <t> ms)`, so a
live check can tell a hit (no line) from a fill.

## Inventory sync (qits-3020)

What the platform GC removed leaves the node too, by pull: at start and every
`QITS_MIRROR_NODE_INVENTORY_INTERVAL` (6 h), `InventorySync` reads what the upstreams still hold and
deletes the cached copies of the rest. A node that was offline while the GC ran catches up on its
first run after it starts.

- **Registry part** (`<artifactsDir>/registry/<path>`): qits-artifacts' `GET
  /artifacts/api/inventory/files`. A file is deleted, with its content type, when the inventory
  names neither its path nor the path it is a checksum of (`.md5`, `.sha1`, `.sha256`, `.sha512`).
- **Images**: qits-artifacts' `GET /artifacts/api/inventory/digests` and qits-mirror's `GET
  /mirror/api/inventory/digests`. One file serves both upstreams, so a digest is deleted only when
  both inventories were read whole and neither names it.
- **Mirror part** (`<artifactsDir>/mirror/<path>`: the picture baselines): never touched. Those bytes are
  never wrong to serve, and the cap bounds them.
- **Only a complete inventory deletes.** Every page is read to `next: null`; any failure, any
  non-200 (qits-artifacts answers `503` while its store is still copied from the Java service), a
  malformed page or a cursor that does not move deletes nothing for that part.
- **Never a new or busy entry.** Only an entry put in place (or, for an image, read) before the read
  began is deleted, and never one being served or filled.

Each run logs one line per part: `inventory sync, registry files: <n> kept, <n> deleted, <n> skipped
(…)`, or `inventory sync, images: nothing deleted because <reason>` as a WARN.

## Endpoints

On `QITS_MIRROR_NODE_BIND_ADDRESS:QITS_MIRROR_NODE_PORT` while git or artifacts is on, no authentication (it
listens only where every lease already holds a githost read credential):

| Request | Answer |
|---|---|
| `GET /git/<project>/<name>/info/refs?service=git-upload-pack` | the advertisement, via `git http-backend` |
| `POST /git/<project>/<name>/git-upload-pack` | the pack, via `git http-backend` |
| anything else under `/git/`, `git-receive-pack` included | `403` (`404` while git is off) |
| a repository the mirror does not hold | `404` — never proxied to githost |
| `GET\|HEAD /artifacts/registry/<path>`, `/artifacts/mirror/<path>` | the artifacts part, above; `404` while it is off |
| `GET\|HEAD /npm/npmjs/<path>`, `/artifacts/npm/<path>` | an npm lockfile path, as `/artifacts/mirror/npm/npmjs/<path>` resp. `/artifacts/registry/artifacts/npm/<path>` (qits-3294); `404` while the artifacts part is off |
| any other method under `/artifacts/` | `405` |
| `GET /live` | `200` whenever the server answers, whatever any part's readiness — the image's `HEALTHCHECK` (`probe`), so the two parts are never coupled through the container's health |
| `GET /ready` | `200` once every part that is on is ready, else `503` with the reasons. With only git on, exactly what it always meant |
| `GET /ready/git` | `200` once every listed repository is held **and** the stream is connected; `503` with the reason, or while git is off |
| `GET /ready/artifacts` | `200` once the part is on, its directory is writable and a token has been obtained; `503` otherwise |
| `GET /ready/images` | `200` once the image listener is bound and the images directory writable; `503` otherwise, or while images is off |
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
| any other method, `…/blobs/uploads/…`, `…/tags/list`, `/v2/_catalog` | `405` with an OCI error body |
| another prefix under `/v2/` | `404` |
| a bad name, or a blob ref that is not a sha256 digest | `400` |
| `/live`, `/ready`, `/ready/<part>` | as above, **only while git and artifacts are both off** (otherwise they are the git listener's) |

## Environment

| Variable | Meaning |
|---|---|
| `QITS_MIRROR_NODE_CLIENT_ID`, `QITS_MIRROR_NODE_CLIENT_SECRET` | the commissioned `node-mirror` client (required; images answers the registry's challenge with it too) |
| `QITS_MIRROR_NODE_TOKEN_URL` | `https://idp.qits.<d>/idp/token` (required) |
| `QITS_MIRROR_NODE_GIT` | the git part; `true` when unset |
| `QITS_MIRROR_NODE_ARTIFACTS` | the artifacts part; `false` when unset |
| `QITS_MIRROR_NODE_GITHOST_URL` | `https://githost.qits.<d>/git` (required while git is on); without its `/git`, also where the repository listing is read (qits-3387) |
| `QITS_MIRROR_NODE_EVENTS_URL` | `https://events.qits.<d>` (required while git is on) |
| `QITS_MIRROR_NODE_PROJECTS_URL` | `https://projects.qits.<d>` (required while git is on; the project listing) |
| `QITS_MIRROR_NODE_REGISTRY_URL` | `https://registry.qits.<d>` (required while artifacts or images is on; one variable for both parts) |
| `QITS_MIRROR_NODE_GO_MODULE_PREFIX` | the platform's Go module prefix, `qits.<d>` (qits-artifacts' `qits.artifacts.go.internal-module-prefix`); optional, read while artifacts is on; not a module path exits `2` |
| `QITS_MIRROR_NODE_ARTIFACTS_DIR` | the artifacts cache; `/var/lib/qits-mirror-node-artifacts` (the runner's volume `qits-system-runner-mirror-artifacts-<id8>`) |
| `QITS_MIRROR_NODE_ARTIFACTS_MIRROR_MAX_BYTES` | the artifacts part's `mirror/` cap in bytes; `21474836480` (20 GiB) |
| `QITS_MIRROR_NODE_IMAGES` | the images part; `false` when unset |
| `QITS_MIRROR_NODE_IMAGES_BIND_ADDRESS` | the image listener's one address; `0.0.0.0` when unset, the runner passes the build network's gateway |
| `QITS_MIRROR_NODE_IMAGES_PORT` | `47381` when unset |
| `QITS_MIRROR_NODE_IMAGES_DIR` | the images cache; `/var/lib/qits-mirror-node-images` (the runner's volume `qits-system-runner-mirror-images-<id8>`) |
| `QITS_MIRROR_NODE_IMAGES_MAX_BYTES` | the images cache's cap; `21474836480` (20 GiB, buildkitd's own store cap) |
| `QITS_MIRROR_NODE_DATA_DIR` | where the mirrors live; `/var/lib/qits-mirror-node` |
| `QITS_MIRROR_NODE_BIND_ADDRESS` | the one address it listens on; `0.0.0.0` when unset |
| `QITS_MIRROR_NODE_PORT` | `8080` when unset; the runner passes `47380` |
| `QITS_MIRROR_NODE_AUDIENCE` | the token's audience; `qits-platform` |
| `QITS_MIRROR_NODE_SYNC_PARALLELISM` | clones and fetches at once; `2` |
| `QITS_MIRROR_NODE_INVENTORY_INTERVAL` | the inventory sync's interval while artifacts or images is on: `90s`, `30m`, `6h`, `1d` or ISO-8601 (`PT6H`); `6h` when unset, at least a second |

A start with a required variable missing exits `2`, naming every one it lacks; so does a flag that
is not `true`/`false`, every part off, both listeners on one port, or a directory it cannot create.
With git off, no git store, sync or event stream runs at all; with git and artifacts both off there
is no git listener. A port it cannot bind exits `1`. Nothing else ends it: a refused listing, a
failed clone and a dropped stream are retried, a failed fill is answered.

## Commands

- `qits-mirror-node` — the daemon.
- `qits-mirror-node --version` — `qits-mirror-node <version>`, before Quarkus starts.
- `qits-mirror-node probe` — `GET http://<bind address, or 127.0.0.1 for 0.0.0.0>:<port>/live` on
  the git listener while git or artifacts is on, else on the image listener
  (`IMAGES_BIND_ADDRESS`/`IMAGES_PORT`); exit 0 on 200, 1 otherwise. The image's `HEALTHCHECK`.

## Layout

```
pom.xml                      standalone root (Quarkus 3.40.1, Java 25)
mirror-node-image/           the pin jar eu.wohlben.qits:qits-mirror-node-image (MirrorNodeImage)
mirror-node/                 the binary: eu.wohlben.qits.mirrornode
docker/Dockerfile            musl toolchain stages, native build → alpine + git + git-daemon,
                             uid 10001, both state directories, HEALTHCHECK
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
