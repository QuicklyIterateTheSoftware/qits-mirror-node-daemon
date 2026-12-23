# qits-mirror-node-daemon — working notes

Read `README.md` first: it is the operator's view of what the mirror does on a node and how the
system runner uses it. This file is the working conventions on top of it. It deliberately mirrors
qits-ci-daemon's `AGENTS.md` (the build, the testing style) and qits-system-runner-daemon's (the image
and its release); where it differs, it says why.

## The rules that shape everything

**A clone of this repo alone builds and tests green.** No docker and no prior `mvn install`
elsewhere. The binary depends on Quarkus alone; only the suite reads the platform maven repository,
for the pacts (`GithostPactTest`, `ProjectsPactTest`, `InventoryPactTest`: qits-pact-consumer and
the providers' golden masters, qits-3387), so `./mvnw verify` needs the `qits-maven` login `qits registry-login` writes.
It is the gate, and it needs `git` with `http-backend` on the machine (Alpine: the `git-daemon`
package; maven-base carries it).

**It compiles to a fully static musl GraalVM native image** (the `toolchain` stage of
`docker/Dockerfile`, qits-3883: a toolchain edit there reaches the next image). No Jackson (`io.vertx.core.json`), no
REST client (`java.net.http`, as qits checkout-daemon), no git library (`ProcessBuilder` and the
`git` CLI, as qits-ci-daemon's `MirrorWorktree`), and the HTTP server is Vert.x core's, as
qits-workspace-daemon's `WorkspaceApi`. Every dependency is a decision about image size and about
whether it links anything glibc-only.

**An empty `defaultValue` is not a default** — so nothing here reads SmallRye at all.
`MirrorNodeSettings` reads the runner's environment raw (`QITS_MIRROR_NODE_*`), and a missing
required variable exits `2` with one sentence. `docker/Dockerfile`'s `build` stage runs the built
binary under `env -i` to prove it.

**A healthy mirror never exits.** A refused listing, a failed clone, a refused or dropped stream are
retried with a backoff, and a failed image fill is answered to its client; only a start it cannot
make (environment, port, a data directory) ends the process.

## The mirror's invariants

- **No write path.** Only `GET …/info/refs?service=git-upload-pack` and `POST …/git-upload-pack`
  reach `git http-backend`; the operation is checked before the repository, so a push is 403 whether
  or not the repository is held, and the child runs with `http.receivepack=false` besides.
- **Never proxy.** A repository the mirror does not hold is 404. Whether a node's leases use the
  mirror at all is the runner's decision, read from `/ready/git` (the container's health is only `/live`).
- **Ready means whole and current**: every repository of the listing held *and* the stream
  connected. Do not loosen either half: a mirror missing a repository fails that clone in every
  workspace, and a disconnected one may serve an origin older than githost's.
- **Fresh by push, never by timer.** Syncs start at start-up (clones of what is not held), on every
  stream (re)connect, the first included (everything, because the stream never replays) and on an
  event (that repository). Do not add a polling loop, and do not make the start fetch the held
  mirrors too: the first connect follows it within milliseconds and fetched them all again
  (qits-3726).
- **One git process per mirror.** `SyncQueue` keeps one sync in flight per repository and folds every
  request made meanwhile into one more; a request for a repository whose sync is only queued, not
  started, is that sync (qits-3726). Two repositories sync side by side, at most
  `…_SYNC_PARALLELISM` (2).
- **Only a whole listing removes a mirror** (qits-3020). `Catalog.removable` answers per project:
  a skipped row makes its listing partial, and a partial or failed listing removes nothing.
  Removals go through `SyncQueue`, keyed by the mirror's directory, never around it.
- **Only a complete inventory deletes a cached file or image** (qits-3020, `InventorySync`). Every
  page read to its end, or nothing is deleted for that part; never an entry put in place after the
  read began, never one pinned for a serve or a fill (`ArtifactStore.pin`, `ImageStore.pin`). The
  `mirror/` part is never inventoried.
- **A mirror is held only once finished.** Clones land in `.<name>.git.clone` and are renamed into
  place; `MirrorStore.held` is `HEAD` existing at the final path. Never serve or fetch into a
  partial clone.
- **The bearer never touches disk or argv.** git gets it as `http.<githostUrl>/.extraHeader` through
  `GIT_CONFIG_COUNT`; `GitRunner` builds every child's environment from scratch (`PATH`, `HOME`, the
  proxy and CA variables, the fixed `GIT_*` settings) so the client secret in the daemon's own
  environment never reaches a child — neither a sync nor an `http-backend` CGI.
- **Artifacts: no write path, no stale reads** (qits-3004). Only GET and HEAD under `/artifacts/`;
  everything else is 405. Only what `ArtifactPaths` positively recognises as immutable is cached —
  never metadata, a `-SNAPSHOT` file, a packument, `@v/list`/`@latest`/sumdb, a query, or a non-200.
  When in doubt, forward: a missed cache costs a round trip, a wrong one a wrong build. A cached file
  appears only by atomic rename; one download per path. The lease's `Authorization` is never read.
- **The `mirror/` part is capped by last read, locally** (qits-3672, `ArtifactStore.trimMirror`):
  over `…_ARTIFACTS_MIRROR_MAX_BYTES` the oldest-mtime files go first, down to 90 %, never a pinned
  one. A hit moves a `mirror/` file's mtime (`ArtifactStore.read`); never a `registry/` file's,
  whose mtime is the inventory sync's put-in-place cut-off.
- **Every name from the network is checked as one path segment** (`Repo.SEGMENT`) before it becomes a
  path: the listing's project ids and repository names, and both URL segments of a request.

## The images part's invariants (qits-3005)

- **No write path, and writes are never proxied.** `ImageHttpServer` answers `GET` and `HEAD` of
  `/v2/`, manifests and blobs, and nothing else: every other method, uploads, `tags/list` and the
  catalog are `405` before any upstream is asked. Do not add a forwarding branch "for completeness" —
  BuildKit never pushes to a mirror, and a push that reached here would be a misconfiguration to
  refuse, not to serve.
- **Content-addressed, and verified before it is held.** A blob or a digest-addressed manifest is
  stored at `blobs/sha256/<hex>` only after its sha256 matched the digest asked; a fill writes to
  `tmp/` and is renamed into place (`ImageStore.Fill.commit`) or deleted. A held file is therefore
  always servable without upstream. Never write into `blobs/` any other way.
- **Tags are never stale.** A manifest asked by tag always goes upstream, and an upstream failure is
  the client's failure. Never answer a tag from what is held, not even "while upstream is down":
  BuildKit falls through to the next mirror on an error, and a stale tag would build the wrong image
  silently.
- **Errors pass through, so BuildKit falls through.** An upstream refusal keeps its status, a
  connection failure is `502`; no upstream `WWW-Authenticate` reaches a client.
- **One fill per digest; never evict what is being served or filled.** `ImageStore` pins a digest
  for the length of a send and holds every running fill; eviction skips both.
- **The bearer stays on its origin.** Redirects are followed by hand (`RegistryUpstream`), and the
  token goes only to the scheme, host and port it was minted for. The client secret and every token
  stay out of logs and exception messages.
- **Readiness is per part.** `/ready/images` is listener bound and directory writable, beside
  `/ready/git` and `/ready/artifacts`; `/ready` is every part that is on, and the container's health
  is only `/live`. The runner routes each part on its own door, so never fold the image cache into
  another part's readiness. With git and artifacts both off, the image listener answers `/live` and
  the doors itself (`GitHttpServer.doors`).

## Module conventions

`eu.wohlben.qits.mirrornode`, one module (`mirror-node`). **`Main` is the only CDI bean.**
Everything below it is a plain class taking its collaborators as constructor arguments — which is
what lets `MirrorNodeEndToEndTest` and `ImageCacheEndToEndTest` wire the whole mirror against
stand-ins exactly as `Main.run` wires it. `--version` and `probe` are answered before Quarkus starts.

## Testing

Plain JUnit 5. **No Mockito, no `@QuarkusTest`.** Real processes and real sockets where the thing
under test *is* the integration: the end-to-end test runs real git against a stand-in platform
(`StandInPlatform`: githost as `git http-backend` over bare repositories, the project and repository listings, the
token endpoint and the event stream, on one loopback port, every door but the token endpoint
refusing a request without the minted bearer). Its git is hermetic (`Gits.environment`:
`GIT_CONFIG_GLOBAL=/dev/null`, `GIT_CONFIG_NOSYSTEM=1`), so neither a developer's nor a workspace's
git configuration reaches it. The image cache's end-to-end test runs against `StandInRegistry`, a
Vert.x registry that challenges every `/v2/` request with a `Bearer` realm and answers the realm only
for the client's HTTP Basic, with a second port as redirect storage. Anything OS-dependent is
`@EnabledOnOs(OS.LINUX)`. Test names are sentences describing the behaviour.

## Releasing

`.config/qits/release.yml` names the `daemon` archetype and declares two artifacts: the image
`qits/qits-mirror-node` with its SBOM, and after it the pin jar `eu.wohlben.qits:qits-mirror-node-image`
(qits-3010), whose `MirrorNodeImage.VERSION` is that image's tag. The image reaches nodes only through
qits-system-service's pom pin on that jar, moved by the maintenance bump after the first adoption;
`qits.system.targets.node-mirror-image` there is only a deployment override.
There is no `deployments.yml` and must not be one: nothing deploys this image.
The suite (`./mvnw verify`) runs as the daemon archetype's `build and test`, before
`build daemon`; the binary's smoke is a RUN in the Dockerfile's `build` stage (qits-3756).

## Formatting

`google-java-format`, 100 columns, two-space indent. Javadoc explains *why* — the tradeoff, the
alternative rejected, the failure it prevents. What the code does is the code's job.
