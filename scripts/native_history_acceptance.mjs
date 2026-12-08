#!/usr/bin/env node
/**
 * REAL installed Pi + compiled Rust P3 history/media acceptance WITHOUT inference.
 * Usage: node scripts/native_history_acceptance.mjs --server-command /absolute/compiled/pi-pocket-server --pi-command /absolute/installed/pi
 * Creates private workspace-sibling .state/native-history-* HOME/agent/project/
 * sessions/tokens/config. Whitelisted environments only, PI_OFFLINE=1, no provider
 * credentials, no tools/MCP/resources except the explicit reviewed history fixture.
 * This is history-stimulus evidence, NOT model/tool execution evidence. The fixture
 * appends only user/toolResult history through actual installed SessionManager;
 * no assistant or agent inference is fabricated. Its test-only readonly cast is
 * documented in the fixture and guarded at runtime. Never install it globally.
 *
 * Tests fresh empty active history; named branched raw/precompaction history;
 * cursor pagination/exclusion/deduplication; two tool image references and their
 * authenticated byte-for-byte PNG downloads; invalid/missing bearer denial;
 * live leaf-only switch returning cursor409 without a disk append; old branch;
 * resetLeaf(null) empty active history despite existing disk messages.
 *
 * No existing configuration/secret is read, no install/build/production operation.
 * Artifacts retained privately. Output only boolean stages and fixed classification.
 * Linux detached owned process-group cleanup; never target another service URL.
 * Does not attest untrusted executables and is not an OS network/tool sandbox.
 * Temporary bind race is mitigated by fresh tokens and exact project matching.
 * No retries of prompt/session work. Only idempotent readiness GETs may retry.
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
  'isolation', 'server', 'authentication', 'session', 'websocket', 'discovery',
  'emptyActive', 'seedHandled', 'namePersisted', 'activeBranch', 'oldBranchExcluded',
  'precompactionRaw', 'pagination', 'toolImages', 'mediaBytes', 'mediaAuth',
  'leafOnlySwitch', 'cursor409', 'oldBranch', 'resetLeafEmpty',
  'piIdle', 'bridgeIdle', 'inferenceAbsent', 'processGroupStopped',
].map(name => [name, false]));
const SAFE = new Set(['native_history_passed', 'invalid_arguments', 'isolation_failed',
  'executable_rejected', 'server_start_failed', 'authentication_failed',
  'invalid_protocol', 'history_contract_failed', 'unexpected_inference', 'process_exited',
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
  const root = await mkdtemp(path.join(state, 'native-history-'));
  check((await lstat(root)).mode % 0o1000 === 0o700, 'isolation_failed');
  for (const dir of ['home', 'agent', 'project', 'sessions', 'tokens', 'config', 'home/config',
    'home/cache', 'home/data', 'home/tmp']) await mkdir(path.join(root, dir), { mode: 0o700 });
  const fixture = path.join(repo, 'scripts/fixtures/native-history-acceptance.ts');
  const fixtureStat = await lstat(fixture);
  check(fixtureStat.isFile() && !fixtureStat.isSymbolicLink(), 'isolation_failed');
  const projectId = 'native-history-isolated';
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
function request(base, token, route, { method = 'GET', body, expected = 200, binary = false } = {}) {
  active();
  return new Promise((resolve, reject) => {
    const payload = body === undefined ? undefined : JSON.stringify(body);
    const req = http.request(new URL(route, base), { method, agent: false,
      headers: { ...(token === null ? {} : { Authorization: `Bearer ${token}` }), ...(payload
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
        try { const bytes = Buffer.concat(chunks); resolve(binary ? { bytes, headers: response.headers } : JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(bytes))); }
        catch { reject(new Failure('invalid_protocol')); }
      });
    });
    requests.add(req);
    const timer = setTimeout(() => req.destroy(new Failure('uncertain')), 12_000);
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
    projects: [{ id: run.projectId, name: 'Isolated native history acceptance', path: run.project }],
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
        'X-Pocket-Acceptance': 'isolated-native-history',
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

const PNG = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jRZkAAAAASUVORK5CYII=', 'base64');
const NAME = 'Pocket native history acceptance';
const COMMANDS = ['pocket-native-history-seed', 'pocket-native-history-old-leaf', 'pocket-native-history-reset'];
const notices = ['POCKET_NATIVE_HISTORY_SEEDED', 'POCKET_NATIVE_HISTORY_OLD_LEAF', 'POCKET_NATIVE_HISTORY_RESET'];
const textOf = item => typeof item.message?.content === 'string' ? item.message.content
  : Array.isArray(item.message?.content) ? item.message.content.filter(p => p.type === 'text').map(p => p.text).join('\n') : '';
class NativeClient {
  constructor(base, run, sessionId) {
    this.waiters = new Map(); this.notice = null; this.snapshot = false;
    this.ready = new Promise(resolve => { this.resolveReady = resolve; });
    this.socket = new Socket(base, run.token, sessionId, event => {
      if (event.type === 'hello') { stages.websocket = true; return; }
      if (event.type === 'extension_ui_pending') {
        check(!this.snapshot && Array.isArray(event.items) && event.items.length === 0
          && Array.isArray(event.resolved) && event.resolved.length === 0);
        this.snapshot = true; this.resolveReady(); return;
      }
      check(event.type === 'rpc' && typeof event.settled === 'boolean');
      const record = event.record; rejectInference(record);
      if (record.type === 'extension_ui_request') {
        check(record.method === 'notify' && record.notifyType === 'info' && this.notice
          && record.message === this.notice.expected && !this.notice.seen, 'history_contract_failed');
        this.notice.seen = true; this.notice.resolve(); return;
      }
      if (record.type !== 'response') return;
      const waiter = this.waiters.get(record.id);
      if (!waiter) {
        check(typeof record.id === 'string' && record.id.startsWith('bridge-') && record.success === true);
        return;
      }
      check(record.command === waiter.command && record.success === true && record.uncertain !== true, 'history_contract_failed');
      this.waiters.delete(record.id); waiter.resolve({ record, settled: event.settled });
    }, true);
  }
  async connect() { await this.socket.connected; await this.ready; }
  rpc(command, fields = {}) {
    const id = randomUUID();
    const promise = new Promise(resolve => { this.waiters.set(id, { command, resolve }); });
    this.socket.rpc(id, { type: command, ...fields }); return promise;
  }
  async command(index) {
    check(!this.notice);
    const notified = new Promise(resolve => { this.notice = { expected: notices[index], seen: false, resolve }; });
    const response = await this.rpc('prompt', { message: '/' + COMMANDS[index] });
    check(response.record.data?.disposition === 'handled', 'history_contract_failed');
    await notified; this.notice = null;
    // A correlated idle probe is a queue barrier, not a replay or inference.
    const idle = await this.rpc('get_state');
    check(idle.record.data?.isStreaming === false && !idle.record.data.isCompacting
      && (idle.record.data.pendingMessageCount ?? 0) === 0, 'history_contract_failed');
    stages.piIdle = true;
    check(idle.settled === true, 'history_contract_failed'); stages.bridgeIdle = true;
  }
}
function pageShape(page) {
  check(Array.isArray(page.items) && (page.nextCursor === null || typeof page.nextCursor === 'string')
    && typeof page.branchId === 'string' && /^[0-9a-f]{64}$/.test(page.branchId)
    && Number.isSafeInteger(page.seq) && page.seq >= 0, 'history_contract_failed');
  for (const item of page.items) check(item.type === 'message' && typeof item.id === 'string'
    && item.message && ['user', 'toolResult'].includes(item.message.role), 'history_contract_failed');
}
async function acceptance(base, run, sessionId) {
  const client = new NativeClient(base, run, sessionId); await client.connect();
  const discovery = (await client.rpc('get_commands')).record.data?.commands;
  check(Array.isArray(discovery) && discovery.filter(c => c.source === 'extension').length === 3
    && COMMANDS.every(name => discovery.some(c => c.name === name && c.source === 'extension')), 'history_contract_failed');
  stages.discovery = true;
  const route = `/api/v1/sessions/${encodeURIComponent(sessionId)}/history`;
  const history = query => request(base, run.token, route + query);
  const empty = await history('?limit=2'); pageShape(empty);
  check(empty.items.length === 0 && empty.nextCursor === null, 'history_contract_failed'); stages.emptyActive = true;
  await client.command(0); stages.seedHandled = true;
  const listed = await request(base, run.token, `/api/v1/sessions?projectId=${encodeURIComponent(run.projectId)}&limit=100`);
  check(Array.isArray(listed.sessions) && listed.sessions.some(s => s.id === sessionId && s.active === true && s.name === NAME), 'history_contract_failed');
  stages.namePersisted = true;
  const full = await history('?limit=100'); pageShape(full);
  const expected = ['POCKET_HISTORY_ROOT', 'POCKET_HISTORY_PRECOMPACTION_RAW', 'POCKET_HISTORY_ACTIVE_BRANCH', 'POCKET_HISTORY_TOOL_IMAGE'];
  check(full.nextCursor === null && JSON.stringify(full.items.map(textOf)) === JSON.stringify(expected), 'history_contract_failed');
  stages.activeBranch = true; stages.oldBranchExcluded = !full.items.some(i => textOf(i) === 'POCKET_HISTORY_OLD_BRANCH');
  stages.precompactionRaw = textOf(full.items[1]) === 'POCKET_HISTORY_PRECOMPACTION_RAW';
  const first = await history('?limit=2'); pageShape(first);
  check(first.items.length === 2 && typeof first.nextCursor === 'string' && first.branchId === full.branchId, 'history_contract_failed');
  const second = await history(`?limit=2&before=${encodeURIComponent(first.nextCursor)}&branchId=${encodeURIComponent(first.branchId)}`);
  pageShape(second);
  check(second.nextCursor === null && second.branchId === first.branchId
    && JSON.stringify([...second.items, ...first.items].map(i => i.id)) === JSON.stringify(full.items.map(i => i.id)), 'history_contract_failed');
  stages.pagination = true;
  const imageItem = full.items[3];
  check(imageItem.message.role === 'toolResult' && imageItem.message.toolCallId === 'pocket-history-image-call'
    && imageItem.message.toolName === 'history_stimulus' && imageItem.message.isError === false, 'history_contract_failed');
  const images = imageItem.message.content.filter(p => p.type === 'image');
  check(images.length === 2 && images.every(i => typeof i.mediaId === 'string' && /^[0-9a-f-]{36}$/.test(i.mediaId)
    && i.mimeType === 'image/png' && i.size === PNG.length && !Object.hasOwn(i, 'data') && !Object.hasOwn(i, 'mediaUnavailable')), 'history_contract_failed');
  // The entire history payload must contain no inline base64, absolute private paths or URLs.
  const raw = JSON.stringify(full);
  check(!raw.includes(PNG.toString('base64')) && !raw.includes(run.root) && !raw.includes('data:image/'), 'history_contract_failed');
  stages.toolImages = true;
  for (const image of images) {
    const mediaRoute = `/api/v1/media/${encodeURIComponent(image.mediaId)}`;
    const blob = await request(base, run.token, mediaRoute, { binary: true });
    check(blob.headers['content-type'] === 'image/png' && blob.bytes.equals(PNG), 'history_contract_failed');
    await request(base, null, mediaRoute, { expected: 401 });
    await request(base, 'deliberately-invalid-acceptance-token', mediaRoute, { expected: 401 });
  }
  stages.mediaBytes = true; stages.mediaAuth = true;
  // File digest on the locally generated private session proves the command only
  // moved the live pointer: a 409 must not be explainable by an ordinary append.
  const sessionFile = path.join(run.root, 'sessions', run.projectId, sessionId + '.jsonl');
  const before = await sessionDigest(sessionFile);
  await client.command(1);
  const after = await sessionDigest(sessionFile);
  check(before === after, 'history_contract_failed'); stages.leafOnlySwitch = true;
  const changed = await request(base, run.token, route + `?limit=2&before=${encodeURIComponent(first.nextCursor)}&branchId=${encodeURIComponent(first.branchId)}`, { expected: 409 });
  check(changed.error?.code === 'history_changed', 'history_contract_failed'); stages.cursor409 = true;
  const old = await history('?limit=100'); pageShape(old);
  check(old.nextCursor === null && old.branchId !== full.branchId
    && JSON.stringify(old.items.map(textOf)) === JSON.stringify(['POCKET_HISTORY_ROOT', 'POCKET_HISTORY_OLD_BRANCH']), 'history_contract_failed'); stages.oldBranch = true;
  await client.command(2);
  check(await sessionDigest(sessionFile) === after, 'history_contract_failed');
  const reset = await history('?limit=100'); pageShape(reset);
  check(reset.items.length === 0 && reset.nextCursor === null && reset.branchId !== old.branchId, 'history_contract_failed'); stages.resetLeafEmpty = true;
  stages.inferenceAbsent = true; client.socket.close();
}
async function sessionDigest(filename) {
  // Only our known generated session file; no directory scan, provider/auth read,
  // payload logs or arbitrary caller-selected file paths. O_NOFOLLOW + size bound.
  const handle = await open(filename, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
  try {
    const stat = await handle.stat();
    check(stat.isFile() && stat.nlink === 1 && stat.size > 0 && stat.size < LIMIT, 'history_contract_failed');
    const bytes = Buffer.alloc(LIMIT + 1); let used = 0;
    while (used < bytes.length) {
      const result = await handle.read(bytes, used, bytes.length - used, null);
      if (!result.bytesRead) break; used += result.bytesRead;
    }
    check(used <= LIMIT, 'history_contract_failed');
    return createHash('sha256').update(bytes.subarray(0, used)).digest('hex');
  } finally { await handle.close(); }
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
  check(session.projectId === isolated.projectId && typeof session.sessionId === 'string' && /^[0-9a-f-]{36}$/i.test(session.sessionId));
  stages.session = true; await acceptance(base, isolated, session.sessionId);
}
async function main() {
  let classification = 'native_history_passed';
  deadline = setTimeout(() => abort('uncertain'), 90_000);
  try { await Promise.race([run(), aborted]); }
  catch (error) { classification = error instanceof Failure ? error.classification : 'local_failure'; }
  try { await cleanup(); }
  catch { classification = 'cleanup_failed'; }
  if (classification === 'native_history_passed' && !Object.values(stages).every(Boolean)) classification = 'history_contract_failed';
  const safe = SAFE.has(classification) ? classification : 'local_failure';
  const passed = safe === 'native_history_passed';
  process.exitCode = passed ? 0 : 1;
  console.log(JSON.stringify({ stages, passed, classification: safe }));
}
main().catch(() => {
  // Last-resort safe classification; no stack/diagnostic/error payload is printed.
  process.exitCode = 1;
  console.log(JSON.stringify({ stages, passed: false, classification: 'local_failure' }));
});
