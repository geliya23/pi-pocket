# Pi Pocket server

A single Linux x86-64 Rust binary: Tokio **current-thread**, Axum HTTP/WebSocket,
rustls with portable ring, native Pi >=1.8 RPC child, and a separate short-lived
systemd updater execution mode. The repository protocol is authoritative.

## Build and run

Rust is built/tested in GitHub Actions, **not on the deployment host**. No local
Rust toolchain is required. The musl build target is
`x86_64-unknown-linux-musl`. Root release automation supplies the committed
ECDSA P-256 SPKI public key that the server embeds at compile time. No OpenSSL
runtime or compiler dependency is required.

```text
pi-pocket-server --version
pi-pocket-server serve --config /etc/pi-pocket/config.json
pi-pocket-server update check --config /etc/pi-pocket/config.json
pi-pocket-server update download --config /etc/pi-pocket/config.json [--target-version 0.2.0]
pi-pocket-server update apply --config /etc/pi-pocket/config.json --confirm [--target-version 0.2.0]
pi-pocket-server update status --config /etc/pi-pocket/config.json
pi-pocket-server update cancel --config /etc/pi-pocket/config.json
pi-pocket-server update execute --config /etc/pi-pocket/config.json
```

`--version` uses Clap's early exit and does not open configuration, tokens,
state, or Pi. Update commands print the protocol update-state JSON to stdout.
Operational errors intentionally do not print request/config/child contents.

Example configuration (replace paths with existing directories):

```json
{
  "bind": "127.0.0.1:8787",
  "piCommand": "/usr/local/bin/pi",
  "tokenFile": "/etc/pi-pocket/connection.token",
  "adminTokenFile": "/etc/pi-pocket/admin.token",
  "stateDir": "/var/lib/pi-pocket",
  "projects": [{"id":"workspace","name":"Workspace","path":"/srv/workspace"}],
  "idleTimeoutSeconds": 300,
  "tlsCertFile": "/etc/pi-pocket/tls/cert.pem",
  "tlsKeyFile": "/etc/pi-pocket/tls/key.pem",
  "updateServiceName": "pi-pocket-update.service"
}
```

Omit both TLS fields only for explicit loopback development. Non-loopback bind
without TLS is rejected. Origin CA certificate and unencrypted private key are
loaded by rustls. The origin certificate's public hostname must match the
client's connection hostname. Bearer secrets are read once, must be distinct,
and must contain at least 32 non-whitespace bytes. Keep token/config/key files
root-readable only. `updatePublicKeyFile`, if set, is an explicit local
administrator override of the embedded public trust anchor; never accept it
from a phone or a remote release.

## Process, boundedness and persistence

- One main-service filesystem lock, one active Pi child. Child cwd comes only
  from a canonicalized configured project. No RPC session switch/path command
  is exposed. Existing sessions are selected by opaque validated UUIDs indexed
  from server-managed Pi session directories, never by client filesystem paths.
- Launches `pi --mode rpc --session-dir DIR --session FILE` without a shell and
  without `--no-session`. Pi writes its native session JSONL. The parent checks
  Pi version and waits for a correlated successful `get_state` before exposing
  the session. A newly opened Pi session may not have a file until first work;
  history is empty while that known session is live.
- Only `agent_settled` (or an explicit startup/recovery `get_state` with no work)
  permits idle shutdown/switch. A prompt acceptance response, phone disconnect,
  or `agent_end` does not finish a task. Work pending acceptance prevents an
  older settlement event from racing with a new command. SIGTERM drains until
  idle, without forcing an active task to stop.
- Child stdout is drained regardless of viewers. stderr is drained and discarded
  rather than logging provider/extension output that could contain credentials.
  Native IDs, response fields and events are preserved. Every outer `rpc` envelope
  also carries the bridge's authoritative `settled` boolean; clients must not
  infer readiness from a native settlement event while work is awaiting acceptance.
- Native stdout LF framing has a 16 MiB cap and drains oversized lines. Native
  image blocks are projected before replay/journal, and public events are capped
  at 512 KiB UTF-8 bytes. Oversized records produce `bridge_incomplete` with the
  authoritative lifecycle, not an automatic history-resync loop. Malformed JSON
  triggers `resync_required`. Complete JSON lines are written through a
  bounded eight-command queue with backpressure; disconnected commands are
  never automatically retried.
- Four concurrent WS viewers maximum. Eight broadcast slots, 256 events / 2 MiB
  replay, 15-second slow-socket timeout. Lag causes explicit resync rather than
  unlimited queues. A single state-directory journal rotates at 2 MiB, retaining
  current and previous generations globally rather than per session. Journals
  are diagnostic evidence, not durable client command acceptance receipts.
  Per-session sequence high-water reservations are atomically persisted in
  blocks of 65,536; a restart skips the reserved range rather than reusing IDs.
  Sequence allocation and broadcast are serialized. Out-of-window/future
  reconnects require history/get_state resync; reservation failures explicitly
  send `resync_required` and close the viewer, never silently reuse a sequence.
- Session name/ID search uses query-bound cursors, 64 candidates, 4096 physical
  directory entries and explicit partial-result reasons. History indexes up to
  64 MiB / 100000 entries, follows ancestry through every entry type, and returns
  at most 100 messages in a 1 MiB envelope. Active leaf and exact native session
  identity are verified through correlated internal probes within a 5s request
  deadline. Continuations require before+branchId and fail closed on change.
- Returned JPEG/PNG/WebP blocks become authenticated opaque media refs, never
  inline base64 in replay/history/journal. Separate private media storage has a
  4 MiB object / 128-object / 64 MiB quota and 24h TTL, digest deduplication and
  bounded owner metadata. GET media accepts only canonical UUIDs and the normal
  connection bearer; it never proxies a URL or exposes a filesystem path.
- Images accept streamed JPEG/PNG/WebP only, maximum 4 MiB and magic-byte MIME
  check. Filenames and IDs are generated UUIDs; `X-Filename` is not used as a
  filesystem path. Uploads are serialized, max 128 files / 64 MiB disk quota,
  stale-file cleanup after 24 hours. A command accepts at most four attachments,
  total 4 MiB, converted to native Pi `{type:image,data,mimeType}` values.

## Updater and systemd coordination

Fixed layout:

```text
/opt/pi-pocket/releases/<canonical-semver>/pi-pocket-server
/opt/pi-pocket/current -> /opt/pi-pocket/releases/<canonical-semver>
/etc/pi-pocket/config.json
/var/lib/pi-pocket/updates/
/var/lib/pi-pocket/control.sock
```

`pi-pocket.service` runs `current/pi-pocket-server serve --config ...`.
`pi-pocket-update.service` is **Type=oneshot** running
`current/pi-pocket-server update execute --config ...`. No permanent updater
daemon is spawned. Both units need the same Pi/provider environment; the
updater needs permission to write the fixed release layout, back up config and
restart only the fixed main service. Set main `TimeoutStopSec=infinity` and
`KillMode=process` so systemd cannot kill an in-flight Pi task during drain.
Root integration owns unit templates, deployment scripts and permissions.

A confirmed admin apply request writes persistent `waitingForIdle` and a
new-work gate before starting the fixed updater unit with direct `systemctl`
arguments. The oneshot survives main-service exit. It waits for authenticated
local quiescence, re-verifies staged signed metadata and artifact hash/length,
extracts one exact regular entry to a staging directory, records rollback
metadata and config backup, atomically replaces `current`, restarts the main
unit, and verifies authenticated local health/version/protocol plus real Pi
`get_state` startup. The local Unix socket is mode 0600 inside a mode-0700
state directory; it uses the connection token and avoids bypassing TLS or
Origin CA hostname validation. It does not permit arbitrary commands.

On failed health, restores previous symlink and config and restarts the old
service. An interrupted `applying` state is recovered by rerunning the updater
oneshot, which restores the recorded previous release. `Restart=on-failure`
with a bounded systemd retry policy is recommended for interruption recovery.
Current and previous release directories are retained; older direct canonical
semver directories are pruned only after a healthy update. Config and Pi
packages are never migrated/upgraded. Active tasks may block indefinitely;
the updater waits up to one day per invocation and never forcibly aborts work.

Cancellation is cooperative while waiting; applying is serialized and cannot
be cancelled once its atomic stage starts. Public API accepts no artifact URL,
command, repository or extraction path. Download checks fixed GitHub release
metadata, DER ECDSA P-256/SHA-256 over **exact manifest bytes**, stable semver,
repository/channel/schema/protocol, minimum server/Pi versions, Linux x86-64
asset identity and fixed HTTPS URL. Streams enforce signed size and SHA-256.
Redirects are restricted to explicit GitHub release hosts. Latest release
metadata uses ETag/304 caching and response caps. Check failures return safe
errors and persistent failure state, never unverified success.

## Tests and known validation boundaries

GitHub CI runs `cargo test`, Clippy and the musl build. Unit tests cover bounded
line/history pagination, constant-time bearer matching, raw-manifest signature
mutation, archive entry/link rejection, file hash/length, fixed paths/URLs,
semver and persistent atomic state/locking. Integration tests start the actual
binary with an executable Python fixture and cover pre-Pi authentication,
admin separation, RPC correlation, disconnect survival, busy-session switch,
image signature/size and opaque names. Python 3 is a CI fixture dependency,
not a production runtime requirement.

The fake child does not prove real-provider inference/tool correctness. Root
integration separately smoke-tests real Pi RPC. No local Rust compiler is used.
Full systemd restart/health rollback fault injection requires an isolated Linux
VM with the fixed production paths and is **not** exercised by unit tests;
pure validation/state tests are not claimed as end-to-end OTA proof.
