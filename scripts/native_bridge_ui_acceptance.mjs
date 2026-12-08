#!/usr/bin/env node
/**
 * REAL installed Pi + REAL compiled Rust bridge, isolated native extension UI
 * acceptance. No model call is requested or authorized. No production processes,
 * provider settings, credentials, root Pi files, install, or compile are touched.
 *
 *   node scripts/native_bridge_ui_acceptance.mjs \
 *     --server-command /absolute/path/to/pi-pocket-server \
 *     --pi-command /absolute/path/to/installed/pi
 *
 * Linux only (owned detached process-group cleanup). Creates a NEW private
 * <workspace>/.state/native-bridge-ui-<random>/ containing home/agent/project/
 * sessions/tokens/config and an executable exec-only Pi wrapper. Both child environments
 * are constructed from a whitelist, never process.env. The wrapper validates
 * bridge-generated version/RPC arguments, then appends all Pi isolation flags and
 * ONLY scripts/fixtures/native-ui-acceptance.ts. PI_OFFLINE=1; no automatic
 * extensions, skills, templates, themes, context files, tools or MCP. Generated
 * connection/admin tokens are local to this run; no existing secrets are read.
 *
 * The explicit extension is intentional test stimulus, NOT a fake Pi/provider.
 * It exercises nine native UI methods; the real callback's PASSED notify verifies
 * five answers (including cancellation). Authenticated REST and masked WebSocket
 * frames traverse the Rust bridge, preserving original request IDs. We inspect
 * empty initial, live select-pending, and empty final/resolved snapshots; every
 * dialog needs its own accepted ack and answered resolution. Prompt must report
 * disposition=handled. Any observed inference/tool event fails immediately.
 *
 * Artifacts are retained privately for inspection; never print their content,
 * paths, IDs, tokens, requests, or raw diagnostics. Output is one boolean-stage /
 * allowlisted classification JSON object, after bounded process-group cleanup.
 *
 * Limits: flags and offline mode are not an OS network/credential sandbox and
 * cannot attest an untrusted supplied executable. Only trusted installed Pi,
 * trusted compiled bridge, and the reviewed explicit extension should be used.
 * A short ephemeral-port reservation/bind race is mitigated with fresh bearer
 * tokens and exact project checks; the script never reuses a supplied service URL.
 * It does NOT prove Android UI, provider inference, or real tool execution. The
 * client never replays a prompt. Native UI command completion is handled+notify,
 * not a fabricated agent_settled; final get_state checks native Pi idle and the
 * bridge's authoritative outer settled state (including handled-prompt recovery).
 */
import { spawn } from 'node:child_process';
import { constants } from 'node:fs';
import { access, lstat, mkdir, mkdtemp, open, realpath, writeFile } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import http from 'node:http';
import net from 'node:net';
import { createHash, randomBytes, randomUUID } from 'node:crypto';
import { TextDecoder } from 'node:util';

const LIMIT = 1024 * 1024;
const stages = Object.fromEntries([
  'isolation', 'server', 'authentication', 'session', 'websocket', 'realPi',
  'discovery', 'initialSnapshot', 'pendingSnapshot', 'select', 'confirm', 'cancel',
  'input', 'editor', 'notify', 'setStatus', 'setWidget', 'setTitle', 'setEditorText',
  'clears', 'callbackResults', 'handled', 'allAcks', 'allResolved', 'finalSnapshot',
  'piIdle', 'bridgeIdle', 'inferenceAbsent', 'processGroupStopped',
].map(name => [name, false]));
const SAFE = new Set(['native_bridge_ui_passed', 'invalid_arguments', 'isolation_failed',
  'executable_rejected', 'server_start_failed', 'authentication_failed',
  'invalid_protocol', 'ui_contract_failed', 'unexpected_inference', 'process_exited',
  'uncertain', 'cleanup_failed', 'local_failure']);
class Failure extends Error {
  constructor(classification) { super('Acceptance failed'); this.classification = classification; }
}
const check = (value, classification = 'invalid_protocol') => { if (!value) throw new Failure(classification); };
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
let child, groupId, stopping = false, cancelled = false, deadline;
const sockets = new Set(), requests = new Set();
let rejectAbort;
const aborted = new Promise((_, reject) => { rejectAbort = reject; });
// A signal before main starts waiting must not create an unhandled rejection.
aborted.catch(() => {});
function abort(classification) {
  if (cancelled || stopping) return;
  cancelled = true; rejectAbort(new Failure(classification));
}
for (const signal of ['SIGINT', 'SIGTERM']) process.on(signal, () => abort('uncertain'));
function active() { check(!cancelled && !stopping, 'uncertain'); }

async function executable(filename, compiled = false) {
  check(path.isAbsolute(filename), 'invalid_arguments');
  try {
    const resolved = await realpath(filename), stat = await lstat(resolved);
    check(stat.isFile(), 'executable_rejected');
    await access(resolved, constants.X_OK);
    if (compiled) {
      const handle = await open(resolved, constants.O_RDONLY | constants.O_NOFOLLOW);
      try {
        const header = Buffer.alloc(4);
        check((await handle.read(header, 0, 4, 0)).bytesRead === 4
          && header.equals(Buffer.from([0x7f, 0x45, 0x4c, 0x46])), 'executable_rejected');
      } finally { await handle.close(); }
    }
    return resolved;
  } catch (error) {
    if (error instanceof Failure) throw error;
    throw new Failure('executable_rejected');
  }
}
function parseArgs() {
  const args = process.argv.slice(2), options = {};
  check(process.platform === 'linux' && args.length === 4, 'invalid_arguments');
  for (let i = 0; i < args.length; i += 2) {
    check(['--server-command', '--pi-command'].includes(args[i]) && !options[args[i]]
      && typeof args[i + 1] === 'string' && path.isAbsolute(args[i + 1]), 'invalid_arguments');
    options[args[i]] = args[i + 1];
  }
  check(options['--server-command'] && options['--pi-command'], 'invalid_arguments');
  return options;
}
async function isolatedRun(piCommand) {
  const repo = await realpath(path.dirname(path.dirname(fileURLToPath(import.meta.url))));
  const state = path.join(path.dirname(repo), '.state');
  await mkdir(state, { recursive: true, mode: 0o700 });
  const stateStat = await lstat(state);
  check(stateStat.isDirectory() && !stateStat.isSymbolicLink() && (stateStat.mode & 0o022) === 0
    && await realpath(state) === state, 'isolation_failed');
  const root = await mkdtemp(path.join(state, 'native-bridge-ui-'));
  check((await lstat(root)).mode % 0o1000 === 0o700, 'isolation_failed');
  for (const dir of ['home', 'agent', 'project', 'sessions', 'tokens', 'config', 'home/config',
    'home/cache', 'home/data', 'home/tmp']) await mkdir(path.join(root, dir), { mode: 0o700 });
  const fixture = path.join(repo, 'scripts/fixtures/native-ui-acceptance.ts');
  const fixtureStat = await lstat(fixture);
  check(fixtureStat.isFile() && !fixtureStat.isSymbolicLink(), 'isolation_failed');
  const projectId = 'native-ui-isolated';
  const env = {
    PATH: [path.dirname(process.execPath), '/usr/local/bin', '/usr/bin', '/bin'].join(':'),
    HOME: path.join(root, 'home'), PI_OFFLINE: '1',
    XDG_CONFIG_HOME: path.join(root, 'home/config'), XDG_CACHE_HOME: path.join(root, 'home/cache'),
    XDG_DATA_HOME: path.join(root, 'home/data'), TMPDIR: path.join(root, 'home/tmp'),
    TERM: 'dumb', LANG: 'C.UTF-8',
  };
  await access('/bin/sh', constants.X_OK); await access('/usr/bin/env', constants.X_OK);
  const wrapper = path.join(root, 'pi-isolated-wrapper');
  const sessionDirectory = path.join(root, 'sessions', projectId);
  const flags = ['--agent-dir', path.join(root, 'agent'), '--no-extensions', '--extension', fixture,
    '--no-skills', '--no-prompt-templates', '--no-themes', '--no-context-files', '--no-tools', '--no-mcp'];
  const quote = value => "'" + value.replaceAll("'", "'\\''") + "'";
  // A tiny exec-only POSIX wrapper avoids a second Node parent orphaning Pi when
  // Rust kills its direct child. All embedded arguments are single-quote escaped;
  // no shell expansion of paths/flags/environment values is possible.
  const wrapperSource = `#!/bin/sh
set -eu
case "$#" in
  1) [ "$1" = '--version' ] || exit 1 ;;
  6) [ "$1" = '--mode' ] && [ "$2" = 'rpc' ] && [ "$3" = '--session-dir' ] \\
       && [ "$4" = ${quote(sessionDirectory)} ] && [ "$5" = '--session' ] || exit 1
     directory=\${6%/*}; name=\${6##*/}; uuid=\${name%.jsonl}
     [ "$directory" = ${quote(sessionDirectory)} ] || exit 1
     case "$uuid" in *[!0123456789abcdefABCDEF-]*) exit 1 ;; esac
     case "$name" in ????????-????-????-????-????????????.jsonl) ;; *) exit 1 ;; esac ;;
  *) exit 1 ;;
esac
cd ${quote(path.join(root, 'project'))}
exec /usr/bin/env -i ${Object.entries(env).map(([key, value]) => quote(key + '=' + value)).join(' ')} ${quote(piCommand)} "$@" ${flags.map(quote).join(' ')}
`;
  await writeFile(wrapper, wrapperSource, { flag: 'wx', mode: 0o700 });
  const token = randomBytes(32).toString('hex'), adminToken = randomBytes(32).toString('hex');
  const tokenFile = path.join(root, 'tokens/connection'), adminTokenFile = path.join(root, 'tokens/admin');
  await writeFile(tokenFile, token + '\n', { flag: 'wx', mode: 0o600 });
  await writeFile(adminTokenFile, adminToken + '\n', { flag: 'wx', mode: 0o600 });
  stages.isolation = true;
  return { root, env, wrapper, token, tokenFile, adminTokenFile, projectId, project: path.join(root, 'project') };
}
async function freePort() {
  active();
  return new Promise((resolve, reject) => {
    const reservation = net.createServer();
    reservation.once('error', () => reject(new Failure('server_start_failed')));
    reservation.listen({ host: '127.0.0.1', port: 0, exclusive: true }, () => {
      const port = reservation.address()?.port;
      reservation.close(error => error || !Number.isInteger(port)
        ? reject(new Failure('server_start_failed')) : resolve(port));
    });
  });
}
function request(base, token, route, { method = 'GET', body, expected = 200 } = {}) {
  active();
  return new Promise((resolve, reject) => {
    const payload = body === undefined ? undefined : JSON.stringify(body);
    const req = http.request(new URL(route, base), { method, agent: false,
      headers: { Authorization: `Bearer ${token}`, ...(payload
        ? { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload) } : {}) },
    }, response => {
      if (response.statusCode !== expected) {
        response.resume();
        return reject(new Failure([401, 403].includes(response.statusCode)
          ? 'authentication_failed' : 'invalid_protocol'));
      }
      let size = 0;
      const chunks = [];
      response.on('data', chunk => {
        size += chunk.length;
        if (size > LIMIT) req.destroy(new Failure('invalid_protocol'));
        else chunks.push(chunk);
      });
      response.on('aborted', () => reject(new Failure('uncertain')));
      response.on('error', () => reject(new Failure('uncertain')));
      response.on('end', () => {
        try { resolve(JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(Buffer.concat(chunks)))); }
        catch { reject(new Failure('invalid_protocol')); }
      });
    });
    requests.add(req);
    const timer = setTimeout(() => req.destroy(new Failure('uncertain')), 3_000);
    req.on('close', () => { clearTimeout(timer); requests.delete(req); });
    req.on('error', error => reject(error instanceof Failure ? error : new Failure('uncertain')));
    req.end(payload);
  });
}
async function startServer(command, run) {
  const port = await freePort(), base = new URL(`http://127.0.0.1:${port}`);
  const configFile = path.join(run.root, 'config/bridge.json');
  await writeFile(configFile, JSON.stringify({ bind: `127.0.0.1:${port}`, piCommand: run.wrapper,
    tokenFile: run.tokenFile, adminTokenFile: run.adminTokenFile, stateDir: run.root,
    projects: [{ id: run.projectId, name: 'Isolated native UI acceptance', path: run.project }],
    idleTimeoutSeconds: 300,
  }), { flag: 'wx', mode: 0o600 });
  active();
  child = spawn(command, ['serve', '--config', configFile], {
    detached: true, cwd: run.project, env: run.env, stdio: ['ignore', 'pipe', 'pipe'],
  });
  // Attach error handlers even when spawn failed before obtaining a PID.
  child.stdout?.on('data', () => {}); child.stderr?.on('data', () => {});
  child.on('error', () => abort('server_start_failed'));
  child.on('exit', () => { if (!stopping) abort('process_exited'); });
  check(Number.isInteger(child.pid) && child.pid > 1 && child.pid !== process.pid, 'server_start_failed');
  groupId = child.pid; // Only this newly created detached group's ID is signalled.
  const until = Date.now() + 20_000;
  while (Date.now() < until) {
    active();
    try {
      const info = await request(base, run.token, '/api/v1/info');
      check(info.protocolVersion === 1 && typeof info.piVersion === 'string', 'invalid_protocol');
      stages.server = true;
      // Negative auth probe uses only a deliberately invalid, non-secret token.
      await request(base, 'deliberately-invalid-acceptance-token', '/api/v1/info', { expected: 401 });
      stages.authentication = true;
      const projects = (await request(base, run.token, '/api/v1/projects')).projects;
      check(Array.isArray(projects) && projects.length === 1 && projects[0].id === run.projectId
        && projects[0].path === run.project, 'isolation_failed');
      return base;
    } catch (error) {
      if (!(error instanceof Failure) || error.classification !== 'uncertain') throw error;
      // Only idempotent readiness GETs retry; never a session, prompt, or UI answer.
      await delay(150);
    }
  }
  throw new Failure('server_start_failed');
}

function frame(opcode, payload = Buffer.alloc(0), fin = true) {
  const bytes = Buffer.isBuffer(payload) ? payload : Buffer.from(payload);
  check(bytes.length <= LIMIT && (opcode < 8 || fin && bytes.length <= 125));
  const extra = bytes.length < 126 ? 0 : bytes.length <= 65535 ? 2 : 8;
  const offset = 2 + extra, output = Buffer.alloc(offset + 4 + bytes.length);
  output[0] = (fin ? 0x80 : 0) | opcode;
  output[1] = 0x80 | (extra === 0 ? bytes.length : extra === 2 ? 126 : 127);
  if (extra === 2) output.writeUInt16BE(bytes.length, 2);
  if (extra === 8) output.writeBigUInt64BE(BigInt(bytes.length), 2);
  const mask = randomBytes(4); mask.copy(output, offset);
  for (let i = 0; i < bytes.length; i++) output[offset + 4 + i] = bytes[i] ^ mask[i % 4];
  return output;
}
class Decoder {
  constructor(text, ping, close) {
    Object.assign(this, { text, ping, close });
    this.buffer = Buffer.alloc(0); this.parts = null; this.size = 0; this.closed = false;
  }
  push(chunk) {
    if (this.closed) return;
    this.buffer = Buffer.concat([this.buffer, chunk]);
    check(this.buffer.length <= 2 * LIMIT + 32);
    while (this.buffer.length >= 2 && !this.closed) {
      const b = this.buffer, opcode = b[0] & 15, fin = !!(b[0] & 0x80), code = b[1] & 127;
      check(!(b[0] & 0x70) && !(b[1] & 0x80) && [0, 1, 8, 9, 10].includes(opcode));
      let size = code, offset = 2;
      if (code === 126) {
        if (b.length < 4) return;
        size = b.readUInt16BE(2); offset = 4; check(size >= 126);
      } else if (code === 127) {
        if (b.length < 10) return;
        const long = b.readBigUInt64BE(2);
        check(long > 65535n && long <= BigInt(LIMIT)); size = Number(long); offset = 10;
      }
      check(size <= LIMIT && (opcode < 8 || fin && size <= 125));
      if (b.length < offset + size) return;
      const payload = b.subarray(offset, offset + size);
      this.buffer = b.subarray(offset + size);
      if (opcode === 8) { check(size !== 1); this.closed = true; this.close(); return; }
      if (opcode === 9) { this.ping(payload); continue; }
      if (opcode === 10) continue;
      if (opcode === 1) { check(this.parts === null); this.parts = []; this.size = 0; }
      else check(this.parts !== null);
      this.parts.push(payload); this.size += size; check(this.size <= LIMIT);
      if (fin) {
        const text = new TextDecoder('utf-8', { fatal: true }).decode(Buffer.concat(this.parts));
        this.parts = null; this.size = 0; this.text(text);
      }
    }
  }
}
class Socket {
  constructor(base, token, sessionId, onEvent, replayFromStart = false) {
    this.closed = false; this.hello = false; this.last = -1;
    this.sessionId = sessionId; this.onEvent = onEvent; this.replayFromStart = replayFromStart;
    sockets.add(this);
    const target = new URL('/api/v1/events', base); target.searchParams.set('sessionId', sessionId);
    // The fresh main connection also inspects startup events for inference. This
    // replays observations only, NEVER a command; snapshot observers stay live.
    if (replayFromStart) target.searchParams.set('since', '0');
    const key = randomBytes(16).toString('base64');
    this.decoder = new Decoder(raw => {
      try { this.event(JSON.parse(raw)); } catch (error) { abort(error instanceof Failure ? error.classification : 'invalid_protocol'); }
    }, data => { if (!this.closed) this.stream.write(frame(10, data)); }, () => { if (!this.closed) abort('uncertain'); });
    this.connected = new Promise((resolve, reject) => {
      this.req = http.request(target, { agent: false, headers: { Authorization: `Bearer ${token}`,
        Connection: 'Upgrade', Upgrade: 'websocket', 'Sec-WebSocket-Version': '13', 'Sec-WebSocket-Key': key,
        'X-Pocket-Acceptance': 'isolated-native-ui',
      } });
      const timer = setTimeout(() => { reject(new Failure('uncertain')); this.close(); }, 5_000);
      this.req.once('upgrade', (response, stream, head) => {
        clearTimeout(timer); this.stream = stream;
        if (this.closed) { stream.destroy(); return; }
        const accept = createHash('sha1').update(key + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64');
        if (response.statusCode !== 101 || response.headers['sec-websocket-accept'] !== accept
          || response.headers.upgrade?.toLowerCase() !== 'websocket'
          || !response.headers.connection?.toLowerCase().split(/\s*,\s*/).includes('upgrade')
          || response.headers['sec-websocket-extensions']) {
          reject(new Failure('invalid_protocol')); this.close(); return;
        }
        stream.on('data', chunk => {
          if (this.closed) return;
          try { this.decoder.push(chunk); } catch (error) { abort(error instanceof Failure ? error.classification : 'invalid_protocol'); }
        });
        for (const event of ['error', 'close', 'end']) stream.on(event, () => { if (!this.closed) abort('uncertain'); });
        resolve();
        if (head.length) { try { this.decoder.push(head); } catch { abort('invalid_protocol'); } }
      });
      this.req.on('response', response => {
        clearTimeout(timer); response.resume(); reject(new Failure([401, 403].includes(response.statusCode)
          ? 'authentication_failed' : 'invalid_protocol')); this.close();
      });
      this.req.on('error', () => {
        clearTimeout(timer); if (!this.closed) { reject(new Failure('uncertain')); abort('uncertain'); }
      });
      this.req.end();
    });
    this.connected.catch(() => {});
  }
  event(event) {
    check(event && event.sessionId === this.sessionId);
    if (event.type === 'hello') {
      check(!this.hello && event.protocolVersion === 1 && Number.isSafeInteger(event.seq) && event.seq >= 0);
      this.hello = true; this.last = this.replayFromStart ? 0 : event.seq;
    } else {
      check(this.hello);
      if (['extension_ui_pending', 'extension_ui_ack', 'extension_ui_rejected'].includes(event.type)) {
        check(!Object.hasOwn(event, 'seq')); // These are intentionally non-sequenced.
      } else {
        if (event.type === 'resync_required' || event.type === 'process_exited') throw new Failure('uncertain');
        check(Number.isSafeInteger(event.seq) && event.seq > this.last);
        this.last = event.seq;
        check(['rpc', 'extension_ui_resolved'].includes(event.type));
      }
    }
    this.onEvent(event, this);
  }
  send(value) {
    active(); check(!this.closed && this.stream && this.hello, 'uncertain');
    this.stream.write(frame(1, JSON.stringify(value)));
  }
  rpc(id, record) { this.send({ type: 'rpc', id, record }); }
  close() {
    if (this.closed) return;
    this.closed = true; this.decoder.closed = true;
    this.stream?.destroy(); this.req?.destroy(); sockets.delete(this);
  }
}
function rejectInference(record) {
  check(record && typeof record.type === 'string');
  if (['agent_start', 'turn_start', 'auto_retry_start', 'auto_compaction_start', 'message_update'].includes(record.type)
    || record.type.startsWith('tool_execution_') || record.message?.role === 'assistant') {
    throw new Failure('unexpected_inference');
  }
}
async function snapshot(base, run, sessionId, verify) {
  active();
  let resolveSnapshot;
  const ready = new Promise(resolve => { resolveSnapshot = resolve; });
  const observer = new Socket(base, run.token, sessionId, (event, socket) => {
    if (event.type === 'hello') return;
    if (event.type === 'rpc') { rejectInference(event.record); return; }
    if (event.type === 'extension_ui_resolved') return;
    check(event.type === 'extension_ui_pending');
    verify(event); socket.close(); resolveSnapshot();
  });
  try { await observer.connected; await ready; } finally { observer.close(); }
}
async function nativeUi(base, run, sessionId) {
  const commandId = randomUUID(), promptId = randomUUID(), idleId = randomUUID();
  const dialogs = new Map(), actions = new Map(), seen = new Set();
  let step = 0, sent = false, idleSent = false;
  let resolveComplete;
  const complete = new Promise(resolve => { resolveComplete = resolve; });
  const order = ['setTitle', 'setStatus', 'setWidget', 'set_editor_text', 'select',
    'confirm', 'confirm', 'input', 'editor', 'setStatus', 'setWidget', 'notify'];
  let main;
  function completeIfReady() {
    stages.allAcks = dialogs.size === 5 && [...dialogs.values()].every(d => d.ack);
    stages.allResolved = dialogs.size === 5 && [...dialogs.values()].every(d => d.resolved);
    if (step !== order.length || !stages.handled || !stages.callbackResults
      || !stages.allAcks || !stages.allResolved || idleSent) return;
    idleSent = true; main.rpc(idleId, { type: 'get_state' });
  }
  function respond(record, response) {
    const actionId = randomUUID();
    dialogs.set(record.id, { actionId, ack: false, resolved: false });
    actions.set(actionId, record.id);
    main.send({ type: 'extension_ui_response', id: actionId, requestId: record.id, response });
  }
  function ui(record) {
    check(sent && step < order.length && record.method === order[step]
      && typeof record.id === 'string' && record.id.length > 0 && record.id.length <= 128
      && !seen.has(record.id), 'ui_contract_failed');
    seen.add(record.id); const index = step++;
    if (['select', 'confirm', 'input', 'editor'].includes(record.method)) {
      check(Number.isSafeInteger(record.expiresAt) && record.expiresAt > Date.now(), 'ui_contract_failed');
    }
    switch (index) {
      case 0:
        check(record.title === 'Pocket native UI acceptance', 'ui_contract_failed'); stages.setTitle = true; break;
      case 1:
        check(record.statusKey === 'pocket-acceptance' && record.statusText === '等待人工交互', 'ui_contract_failed');
        stages.setStatus = true; break;
      case 2:
        check(record.widgetKey === 'pocket-acceptance' && record.widgetPlacement === 'aboveEditor'
          && JSON.stringify(record.widgetLines) === JSON.stringify(['实际 Pi UI 协议验收', '非模型推理']), 'ui_contract_failed');
        stages.setWidget = true; break;
      case 3:
        check(record.text === 'Pocket UI suggestion', 'ui_contract_failed'); stages.setEditorText = true; break;
      case 4:
        check(record.title === 'Pocket select' && JSON.stringify(record.options) === JSON.stringify(['保留', '拒绝']), 'ui_contract_failed');
        stages.select = true;
        // Hold the first dialog open while a second authenticated socket inspects
        // authoritative pending state. It must retain the ORIGINAL Pi request ID.
        snapshot(base, run, sessionId, event => {
          check(Array.isArray(event.items) && event.items.length === 1
            && event.items[0].id === record.id && event.items[0].method === 'select'
            && event.items[0].title === record.title
            && JSON.stringify(event.items[0].options) === JSON.stringify(record.options)
            && event.items[0].expiresAt === record.expiresAt
            && Array.isArray(event.resolved) && event.resolved.length === 0, 'ui_contract_failed');
          stages.pendingSnapshot = true;
        }).then(() => respond(record, { value: '保留' })).catch(error => abort(error instanceof Failure ? error.classification : 'invalid_protocol'));
        break;
      case 5:
        check(record.title === 'Pocket confirm' && record.message === '仅确认这项无副作用协议验收', 'ui_contract_failed');
        stages.confirm = true; respond(record, { confirmed: true }); break;
      case 6:
        check(record.title === 'Pocket cancel' && record.message === '必须取消而非自动确认', 'ui_contract_failed');
        stages.cancel = true; respond(record, { cancelled: true }); break;
      case 7:
        check(record.title === 'Pocket input' && record.placeholder === '输入验收文本', 'ui_contract_failed');
        stages.input = true; respond(record, { value: 'Pocket input value' }); break;
      case 8:
        check(record.title === 'Pocket editor' && record.prefill === '原始文本\n第二行', 'ui_contract_failed');
        stages.editor = true; respond(record, { value: '修改文本\n第二行' }); break;
      case 9:
        check(record.statusKey === 'pocket-acceptance' && record.statusText === undefined, 'ui_contract_failed'); break;
      case 10:
        check(record.widgetKey === 'pocket-acceptance' && record.widgetLines === undefined, 'ui_contract_failed');
        stages.clears = true; break;
      case 11:
        check(record.message === 'POCKET_NATIVE_UI_PASSED' && record.notifyType === 'info', 'ui_contract_failed');
        stages.notify = true; stages.callbackResults = true; break;
      default: throw new Failure('ui_contract_failed');
    }
    completeIfReady();
  }
  main = new Socket(base, run.token, sessionId, event => {
    if (event.type === 'hello') { stages.websocket = true; return; }
    if (event.type === 'extension_ui_pending') {
      check(!stages.initialSnapshot && Array.isArray(event.items) && event.items.length === 0
        && Array.isArray(event.resolved) && event.resolved.length === 0, 'ui_contract_failed');
      stages.initialSnapshot = true; main.rpc(commandId, { type: 'get_commands' }); return;
    }
    if (event.type === 'extension_ui_rejected') throw new Failure('ui_contract_failed');
    if (event.type === 'extension_ui_ack') {
      const original = actions.get(event.id), dialog = dialogs.get(original);
      check(dialog && !dialog.ack && event.requestId === original && event.status === 'accepted', 'ui_contract_failed');
      dialog.ack = true; completeIfReady(); return;
    }
    if (event.type === 'extension_ui_resolved') {
      const dialog = dialogs.get(event.requestId);
      check(dialog && !dialog.resolved && event.status === 'answered', 'ui_contract_failed');
      dialog.resolved = true; completeIfReady(); return;
    }
    check(event.type === 'rpc' && typeof event.settled === 'boolean');
    const record = event.record; rejectInference(record);
    if (record.type === 'extension_ui_request') { ui(record); return; }
    if (record.type !== 'response') return;
    check(record.success === true, 'ui_contract_failed');
    if (record.id === commandId) {
      check(!sent && record.command === 'get_commands' && Array.isArray(record.data?.commands)
        && record.data.commands.some(c => c.name === 'pocket-native-ui-acceptance' && c.source === 'extension')
        && record.data.commands.filter(c => c.source === 'extension').length === 1, 'ui_contract_failed');
      stages.realPi = true; stages.discovery = true; sent = true;
      main.rpc(promptId, { type: 'prompt', message: '/pocket-native-ui-acceptance' });
    } else if (record.id === promptId) {
      check(!stages.handled && record.command === 'prompt' && record.data?.disposition === 'handled', 'ui_contract_failed');
      stages.handled = true;
    } else if (record.id === idleId) {
      check(idleSent && record.command === 'get_state' && record.data?.isStreaming === false
        && !record.data.isCompacting && (record.data.pendingMessageCount ?? 0) === 0
        && (!record.data.steeringMessages || record.data.steeringMessages.length === 0)
        && (!record.data.followUpMessages || record.data.followUpMessages.length === 0), 'ui_contract_failed');
      stages.piIdle = true;
      check(event.settled === true, 'ui_contract_failed');
      stages.bridgeIdle = true; resolveComplete();
    }
    completeIfReady();
  }, true);
  await main.connected;
  await complete;
  await snapshot(base, run, sessionId, event => {
    check(Array.isArray(event.items) && event.items.length === 0
      && Array.isArray(event.resolved) && event.resolved.length === 5, 'ui_contract_failed');
    const originals = new Set();
    for (const item of event.resolved) {
      check(dialogs.has(item.requestId) && !originals.has(item.requestId) && item.status === 'answered', 'ui_contract_failed');
      originals.add(item.requestId);
    }
    stages.finalSnapshot = true;
  });
  stages.inferenceAbsent = true;
  main.close();
}
function groupAlive() {
  if (!groupId) return false;
  try { process.kill(-groupId, 0); return true; }
  catch (error) { return error?.code !== 'ESRCH'; }
}
async function cleanup() {
  stopping = true; clearTimeout(deadline);
  for (const socket of [...sockets]) socket.close();
  for (const req of [...requests]) req.destroy();
  if (!groupId) { stages.processGroupStopped = true; return; }
  const signal = name => {
    if (!groupAlive()) return;
    try { process.kill(-groupId, name); } catch (error) { if (error?.code !== 'ESRCH') throw new Failure('cleanup_failed'); }
  };
  signal('SIGTERM');
  let until = Date.now() + 2_500;
  while (groupAlive() && Date.now() < until) await delay(50);
  if (groupAlive()) {
    signal('SIGKILL'); until = Date.now() + 2_500;
    while (groupAlive() && Date.now() < until) await delay(50);
  }
  check(!groupAlive(), 'cleanup_failed');
  stages.processGroupStopped = true;
}
async function run() {
  const options = parseArgs();
  const serverCommand = await executable(options['--server-command'], true);
  const piCommand = await executable(options['--pi-command']);
  const isolated = await isolatedRun(piCommand);
  const base = await startServer(serverCommand, isolated);
  const session = await request(base, isolated.token, '/api/v1/sessions', {
    method: 'POST', body: { projectId: isolated.projectId },
  });
  check(session.projectId === isolated.projectId && typeof session.sessionId === 'string'
    && /^[0-9a-f-]{36}$/i.test(session.sessionId));
  stages.session = true;
  await nativeUi(base, isolated, session.sessionId);
}
async function main() {
  let classification = 'native_bridge_ui_passed';
  deadline = setTimeout(() => abort('uncertain'), 90_000);
  try { await Promise.race([run(), aborted]); }
  catch (error) { classification = error instanceof Failure ? error.classification : 'local_failure'; }
  try { await cleanup(); }
  catch { classification = 'cleanup_failed'; }
  if (classification === 'native_bridge_ui_passed' && !Object.values(stages).every(Boolean)) classification = 'ui_contract_failed';
  const safe = SAFE.has(classification) ? classification : 'local_failure';
  const passed = safe === 'native_bridge_ui_passed';
  process.exitCode = passed ? 0 : 1;
  console.log(JSON.stringify({ stages, passed, classification: safe }));
}
main().catch(() => {
  // Last-resort safe classification; no stack/diagnostic/error payload is printed.
  process.exitCode = 1;
  console.log(JSON.stringify({ stages, passed: false, classification: 'local_failure' }));
});
