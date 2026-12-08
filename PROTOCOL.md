# Pi Pocket protocol v1

Fixed repository: geliya23/pi-pocket. Initial release: 0.1.0, Android versionCode 1, minSdk 26, Pi >=1.8.0. All timestamps ISO-8601 UTC. JSON property names camelCase. Unknown response/event fields must be ignored. Errors: HTTP status plus `{ "error": {"code":"...","message":"..."} }`.

## Authentication and transport
All `/api/v1` endpoints require `Authorization: Bearer <connection token>`. `/api/v1/updates/*` requires a distinct admin token instead. No bearer tokens in URLs, logs, or public pairing data. HTTP/WS only for explicit localhost development; remote uses HTTPS/WSS. `/health` returns minimal `{"status":"ok"}` only, no sensitive state. WebSocket authentication before upgrade and before creating Pi.

## REST
- GET `/api/v1/info` -> `{serverVersion,protocolVersion:1,piVersion,capabilities:[...]}`.
- GET `/api/v1/projects` -> `{projects:[{id,name,path}]}`; projects from server config, never arbitrary client-supplied cwd.
- GET `/api/v1/sessions?projectId=...&before=...&limit=50` -> `{sessions:[{id,name,projectId,updatedAt,active}],nextCursor:null|string}`. Bounded limits, opaque cursor.
- POST `/api/v1/sessions` body `{projectId,resumeSessionId?:string}` -> `{sessionId,projectId}`. Only one active Pi process; trying to switch during active work returns 409, never silently kills a task.
- GET `/api/v1/sessions/{id}/history?before=...&limit=50` -> `{items:[<native Pi session message entries>],nextCursor:null|string,seq:number}`. Entry shape typically `{id,parentId,type:"message",timestamp,message:{role,content,...}}`. Must stream/bound file processing rather than load whole history. Never expose arbitrary filesystem paths as session selectors.
- POST `/api/v1/attachments` raw streamed body, Content-Type image/jpeg|image/png|image/webp, `X-Filename` optional -> `{id,mime,size,name}`. Limit uploaded image 4 MiB (Android resizes before upload); safe opaque server-generated names. Images only in v1. At most four attachments per command and 4 MiB combined decoded image bytes per command; client must check the aggregate after resizing.

## Session WebSocket
GET `/api/v1/events?sessionId=<id>&since=<seq>` with bearer header. One active session per connection. Server first sends `{type:"hello",protocolVersion:1,serverVersion,sessionId,seq}`.
Client command: `{type:"rpc",id:"uuid",record:{type:"prompt",message:"..."},attachmentIds?:["opaque-id"]}`. Server validates record type, injects top-level id into Pi record, translates attachments to Pi image content, strips bridge-only fields, writes complete LF-terminated JSON object with backpressure.
Server event: `{type:"rpc",sessionId,seq:number,settled:boolean,record:<Pi response or session event>}`. Outer settled is the authoritative combined Pi + bridge pending-work idle state on every RPC envelope; clients use busy=!settled, while absent fields from older bridges may fall back to native agent_settled. Preserve native response.id and all event fields. Supported RPCs at least prompt,steer,follow_up,abort,get_state,get_available_models,set_model,set_thinking_level,get_session_stats,set_session_name,get_commands,compact,clear_queue. Prompt response means accepted, not finished; use agent_settled for idle. On missing replay window server sends `{type:"resync_required",sessionId,seq}`; client retrieves recent history/get_state and reconnects as necessary. On child exit send `{type:"process_exited",sessionId,seq,code}`. Do not automatically retry commands with uncertain acceptance after disconnect. UI parses text_delta/thinking_delta/tool events from native Pi structures and groups bounded text by turn.
Server must keep reading stdout even without a connected phone; bounded memory replay, limited disk journal and resync instead of unbounded queues. stderr is diagnostics only. Task survives phone disconnect. Idle TTL only applies when agent fully settled, no queued work, and no viewers. Persist sessions using Pi's normal session manager, NOT --no-session.

## Extension UI subprotocol

Bridges advertise `extensionUi` in `/api/v1/info.capabilities`. Clients must not send extension responses to an older bridge without this capability. UI responses are **not** ordinary RPC commands and never share their work-command outbox.

Pi requests arrive inside the ordinary sequenced RPC event as `record:{type:"extension_ui_request",id,method,...}`. Dialog requests additionally carry bridge `expiresAt` (Unix epoch milliseconds). Supported methods:

| Method | Fields | Client response |
| --- | --- | --- |
| `select` | `title`, `options:string[]`, optional `timeout` in ms | `value` equal to one listed option, or cancellation |
| `confirm` | `title`, `message`, optional `timeout` | explicit `confirmed:boolean`, or cancellation |
| `input` | `title`, optional `placeholder`, optional `timeout` | `value:string`, or cancellation |
| `editor` | `title`, optional `prefill` | `value:string`, or cancellation |
| `notify` | `message`, optional `notifyType:info\|warning\|error` | none |
| `setStatus` | `statusKey`, optional `statusText` (omission clears) | none |
| `setWidget` | `widgetKey`, optional `widgetLines:string[]` (omission clears), optional `widgetPlacement:aboveEditor\|belowEditor` | none |
| `setTitle` | `title` | none |
| `set_editor_text` | `text` | none; never automatically send it as a prompt |

Client response: `{type:"extension_ui_response",id:"transport-uuid",requestId:"pi-request-id",response:{value:string}|{confirmed:boolean}|{cancelled:true}}`. Exactly one response variant is allowed and must match the pending method. The bridge writes `{type:"extension_ui_response",id:requestId,...response}` to Pi stdin, preserving the **Pi request id**, not replacing it with the transport id.

Direct, unsequenced transport acknowledgement: `{type:"extension_ui_ack",sessionId,id,requestId,status:"accepted"}`. This means the bridge accepted the response into its bounded writer queue, not that Pi completed a callback. A direct rejection is `{type:"extension_ui_rejected",sessionId,id,requestId,status:"rejected",error:"UI response unavailable"}`; expired, unknown, duplicate, invalid and already-answered requests use the same generic rejection. Never echo response values, provider errors or diagnostics in acknowledgement/rejection. Rejection is followed by a fresh pending snapshot: only a request still pending there, with no terminal tombstone, can become available for another explicit user action; it is never answered automatically. A locally proven refusal before invoking WebSocket.send likewise permits manual retry, whereas failures after entering send remain uncertain.

A sequenced event `{type:"extension_ui_resolved",sessionId,seq,requestId,status:"answered"|"expired"|"unavailable"}` dismisses the request on other clients. After hello/replay, the bridge sends an unsequenced snapshot `{type:"extension_ui_pending",sessionId,items:[<pending requests with expiresAt>],resolved:[{requestId,status}],presentation:[<sanitized setStatus/setWidget/setTitle requests>]}`. The snapshot is authoritative for dialog availability; presentation replaces the client's status/widget/title maps. Presentation retains at most 32 statuses, 32 widgets and one title within 64 KiB, evicting oldest items when necessary; total snapshot is bounded to 384 KiB. Notifications and editor suggestions are never cached in presentation; clients must not replay editor text over a locally edited draft. A reconnect never resends a UI response automatically; a response whose transport acknowledgement was lost remains visibly uncertain until reconciliation.

Safety and bounds:
- At most 32 pending dialogs and 256 KiB total pending serialized request bytes per active session. Pending lifetime is `min(Pi timeout,300000ms)`, or 300000ms if omitted. Disconnect does not approve or destroy a pending request. Expiry/overflow can send only `cancelled:true`, never confirmation or a default selection.
- Method/field schemas are allowlisted. IDs/keys at most 128 characters; title/message at most 8192; options at most 64, each at most 512; editor/input values/prefill/editor-text at most 65536; notification text at most 4096; widgets at most 100 lines, each at most 512. Presentation maps and resolved tombstones are bounded.
- A lock makes response validation, queue reservation and claiming a request atomic: first valid response wins across clients. One-way methods cannot receive responses. User cancellation/back navigation is cancellation, never implicit approval. Native dialogs must not auto-confirm on rotation, backgrounding or timeout.
- Extension editor suggestions never automatically modify even an empty local draft; replacement requires an explicit user choice, and SENDING/UNCERTAIN commands block replacement. No extension UI text is interpreted as HTML, shell code or an automatic prompt.
- `get_commands` returns a curated `data.commands:[{name,description,source}]` list (maximum 200, source `extension|prompt|skill`). Host paths/`sourceInfo` are excluded. Users explicitly select and confirm `/name` execution through the ordinary reliable prompt outbox; discovery does not execute commands.

## Service configuration and CLI
Server config JSON via `pi-pocket-server serve --config PATH`. Fields: bind:string (default 127.0.0.1:8787), piCommand:string (default pi), tokenFile:string, adminTokenFile:string, stateDir:string, projects:[{id,name,path}], idleTimeoutSeconds:300, tlsCertFile?:string,tlsKeyFile?:string, updatePublicKeyFile?:string, updateServiceName?:string. Secrets are file contents read once; do not return them. `--version` prints version and exits without touching state. TLS optional for local test; production rustls with Origin CA.
The same binary provides `update check|download|apply|status|cancel --config PATH` and an updater execution subcommand suitable for a separate systemd oneshot. No permanent second updater process.

## Service OTA
GET `/api/v1/updates/server` -> `{currentVersion,availableVersion:null|string,releaseUrl,compatible,notes}`; GET `/api/v1/updates/status` -> `{state,targetVersion?,message?,updatedAt?}`. POST `/api/v1/updates/check`, `/download` (body `{version?}`), `/apply` (body `{version,confirm:true}`), `/cancel` -> update state. Admin bearer required. States idle,checking,available,downloading,downloaded,waitingForIdle,applying,healthy,rolledBack,failed,cancelled. Only fixed repository, no client-supplied artifact URLs/paths/commands. Incompatible, bad hash/signature, downgrade, wrong architecture rejected. Active task blocks application but not download. Updater owns lock and persistent state, atomically switches current symlink, restarts only fixed main systemd unit, probes health and authenticated info/RPC startup, rolls back if failure. Keep current+previous versions and config backup. No Pi package self-upgrade.

## Release assets and signature
Release tag `vX.Y.Z`, signed APK named `pi-pocket-X.Y.Z.apk`, server `pi-pocket-server-X.Y.Z-linux-x86_64-musl.tar.gz` containing ONLY pi-pocket-server (tar extraction must reject links/path traversal; alternatively verify and safely extract exact entry). Also `release-manifest.json`, `release-manifest.sig` (DER-encoded ECDSA P-256/SHA-256 signature over EXACT manifest bytes), `SHA256SUMS.txt`.
Repository-root `release-public-key.pem` is SPKI PEM trust anchor committed to source. Android packages a copy as res/raw/release_public_key.pem; Rust embeds root file. Root integration owns generation and GitHub signing secrets. Download checksum from same release alone is NOT authenticity.
Manifest shape:
```
{"schemaVersion":1,"channel":"stable","repository":"geliya23/pi-pocket","version":"0.1.0","versionCode":1,"protocolVersion":1,"minServerVersion":"0.1.0","minPiVersion":"1.8.0","minAndroidSdk":26,"publishedAt":"...","apkSigningCertSha256":"lowercase 64 hex","assets":[{"kind":"android-apk","platform":"android","name":"pi-pocket-0.1.0.apk","url":"https://github.com/geliya23/pi-pocket/releases/download/v0.1.0/pi-pocket-0.1.0.apk","size":123,"sha256":"lowercase64hex"},{"kind":"linux-server","platform":"linux-x86_64-musl","name":"pi-pocket-server-0.1.0-linux-x86_64-musl.tar.gz","url":"...","size":123,"sha256":"..."}]}
```
Anonymous GitHub latest Release API, ignore drafts/prereleases, ETag and bounded caching, handle rate limit/network/404 and API response size limit. Trust only fixed repo assets and HTTPS GitHub/release-assets redirect hosts. Compare Android versionCode numerically, server via semver. Android additionally checks package id io.github.geliya23.pipocket, certificate matches installed APK, archive version and compatible SDK/protocol, then PackageInstaller with explicit user confirmation. Token never embedded into APK. Background keepalive/polling forbidden in v1; foreground check throttled, manual always available.
