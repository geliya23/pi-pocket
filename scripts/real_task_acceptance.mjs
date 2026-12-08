#!/usr/bin/env node
/**
 * Opt-in, ONE-prompt acceptance of an operator-started LOCAL temporary Rust bridge
 * and its already configured real Pi. No dependencies; never starts Pi/a server,
 * reads provider configuration, changes production configuration, or retries work.
 *
 * Operator prerequisites (do these separately; this script does NOT do them):
 * - Start a temporary bridge, with separate state/session storage and ONLY the
 *   isolated project below. Use the real configured Pi, not a fixture. Never point
 *   this script at production. Bridge/Pi configuration and credentials stay under
 *   operator control. A loopback URL alone cannot attest a process is temporary.
 * - Under the repository's workspace parent create a dedicated private directory:
 *     <workspace>/.pi-pocket-real-task-acceptance/<unique-run-name>/
 *   The run name must have 8-80 ASCII letters/digits/_/-. No symlinks. Its ONLY
 *   initial entry must be .pi-pocket-real-task-marker, containing an operator-
 *   chosen 24-128 character random marker (letters/digits/_/-, optional final LF).
 *   The run directory and marker must be private (0700 / 0600 respectively).
 * - Configure that exact absolute directory as the temporary bridge's sole
 *   project, with an isolated projectId. The bridge must have no active session.
 *
 * Usage (flag values, never a literal credential on the command line):
 *   node scripts/real_task_acceptance.mjs --base-url http://127.0.0.1:PORT \
 *     --token-file /absolute/private/connection-token --project-id isolated-id \
 *     --project-path /absolute/workspace/.pi-pocket-real-task-acceptance/run-name \
 *     --expected-marker OPERATOR_RANDOM_MARKER --allow-inference
 *   node scripts/real_task_acceptance.mjs --self-test
 *
 * No --allow-inference => no network, no token read, no file writes. Normal runs
 * create input.txt/output.txt exclusively and leave all evidence for inspection;
 * use a NEW run directory for another attempt. No cleanup, abort, replay, model
 * changes, or provider retries are issued by this script. On uncertain failure
 * the operator must inspect/stop the temporary task before considering a retry.
 * Pi's own configured retries/hooks are outside this client's control.
 *
 * Passing needs a fresh on-disk random challenge (not present in the prompt),
 * correlated tool starts/ends, read/edit/bash success, exactly `pwd`, a terminal
 * assistant stop, the fixed answer, and native agent_settled WITH outer settled.
 * A canned answer or success-shaped tool events alone cannot pass. This is NOT
 * attestation against a malicious bridge/Pi that forges events AND changes files,
 * nor a tool sandbox: the operator must provide safe temporary process isolation.
 * --self-test exercises only framing/encoding; it is NOT real-Pi evidence.
 *
 * stdout: one safe JSON object, boolean stages + allowlisted classification only.
 * Never prints URLs, paths, session IDs, token/prompt/content, or upstream errors.
 * Exit 0 = passed (or framing self-test passed); 1 = failed; 2 = inference refused.
 */
import { constants } from 'node:fs';
import { access, lstat, open, readdir, realpath } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import http from 'node:http';
import https from 'node:https';
import { createHash, randomBytes, randomUUID } from 'node:crypto';
import assert from 'node:assert/strict';
import { TextDecoder } from 'node:util';

const MAX_BYTES = 2 * 1024 * 1024;
const HTTP_TIMEOUT_MS = 20_000;
const TASK_TIMEOUT_MS = 180_000;
const MARKER_FILE = '.pi-pocket-real-task-marker';
const ANSWER = 'PI_POCKET_REAL_TASK_ACCEPTED';
const INITIAL_OUTPUT = 'result=WAITING\n';
const SAFE_CLASSES = new Set([
  'passed', 'framing_only', 'inference_not_allowed', 'invalid_arguments',
  'isolation_rejected', 'token_file_rejected', 'bridge_rejected',
  'authentication_failed', 'protocol_rejected', 'prompt_rejected',
  'tool_policy_failed', 'tool_failed', 'file_assertion_failed',
  'assistant_incomplete', 'answer_missing', 'provider_authentication',
  'provider_quota_or_rate_limit', 'provider_unavailable', 'provider_error',
  'assistant_aborted', 'assistant_length_limit', 'assistant_deferred',
  'uncertain', 'local_failure', 'self_test_failed',
]);
class Failure extends Error {
  constructor(classification) { super('Acceptance failed'); this.classification = classification; }
}
function fail(classification) { throw new Failure(classification); }
function requireThat(condition, classification) { if (!condition) fail(classification); }
const stages = Object.fromEntries([
  'explicitConsent', 'isolation', 'tokenPrivate', 'bridge', 'session', 'websocket',
  'promptAccepted', 'settled', 'assistantTerminal', 'read', 'edit', 'bash',
  'fileAssertion', 'answerMarker',
].map(name => [name, false]));
let reported = false;
let dispose = () => {};
function report(classification, resultStages = stages) {
  if (reported) return;
  reported = true;
  dispose();
  const safe = SAFE_CLASSES.has(classification) ? classification : 'local_failure';
  const passed = safe === 'passed' || safe === 'framing_only';
  process.exitCode = passed ? 0 : safe === 'inference_not_allowed' ? 2 : 1;
  console.log(JSON.stringify({ stages: resultStages, passed, classification: safe }));
}
for (const signal of ['SIGINT', 'SIGTERM']) process.on(signal, () => report('uncertain'));

function parseArgs(argv) {
  if (argv.length === 1 && argv[0] === '--self-test') return { selfTest: true };
  const accepted = new Set(['--base-url', '--token-file', '--project-id', '--project-path', '--expected-marker']);
  const options = {};
  for (let i = 0; i < argv.length; i++) {
    const flag = argv[i];
    requireThat(!Object.hasOwn(options, flag), 'invalid_arguments');
    if (flag === '--allow-inference') { options[flag] = true; continue; }
    requireThat(accepted.has(flag) && argv[i + 1] && !argv[i + 1].startsWith('--'), 'invalid_arguments');
    options[flag] = argv[++i];
  }
  // Consent is checked before reading any file or contacting a bridge.
  requireThat(options['--allow-inference'] === true, 'inference_not_allowed');
  stages.explicitConsent = true;
  for (const flag of accepted) requireThat(typeof options[flag] === 'string', 'invalid_arguments');
  requireThat(/^[A-Za-z0-9][A-Za-z0-9_-]{0,79}$/.test(options['--project-id']), 'invalid_arguments');
  requireThat(/^[A-Za-z0-9_-]{24,128}$/.test(options['--expected-marker']), 'invalid_arguments');
  let base;
  try { base = new URL(options['--base-url']); } catch { fail('invalid_arguments'); }
  // Literal loopback only: no DNS overrides, proxy, redirects, remote production,
  // URL credentials, or insecure TLS overrides. HTTPS verifies its normal CA/name.
  requireThat(['http:', 'https:'].includes(base.protocol)
    && ['127.0.0.1', '[::1]'].includes(base.hostname)
    && !base.username && !base.password && !base.search && !base.hash
    && base.pathname === '/', 'invalid_arguments');
  return { base, tokenPath: options['--token-file'], projectId: options['--project-id'],
    projectPath: options['--project-path'], marker: options['--expected-marker'] };
}

function ownedPrivate(stat) {
  return (stat.mode & 0o077) === 0 && (typeof process.getuid !== 'function' || stat.uid === process.getuid());
}
async function readRegular(file, limit, classification, privateOnly = false) {
  let handle;
  try {
    handle = await open(file, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
    const stat = await handle.stat();
    requireThat(stat.isFile() && stat.nlink === 1 && stat.size <= limit
      && (!privateOnly || ownedPrivate(stat)), classification);
    // Bounded even if another process grows the file after fstat. NONBLOCK also
    // prevents an accidentally supplied FIFO from hanging before type validation.
    const bytes = Buffer.alloc(limit + 1);
    let used = 0;
    while (used < bytes.length) {
      const { bytesRead } = await handle.read(bytes, used, bytes.length - used, null);
      if (bytesRead === 0) break;
      used += bytesRead;
    }
    requireThat(used <= limit, classification);
    return new TextDecoder('utf-8', { fatal: true }).decode(bytes.subarray(0, used));
  } catch (error) {
    if (error instanceof Failure) throw error;
    fail(classification);
  } finally { await handle?.close(); }
}
async function validateIsolation(options, initial) {
  try {
    const repo = await realpath(path.dirname(path.dirname(fileURLToPath(import.meta.url))));
    const workspace = path.dirname(repo);
    const dedicated = path.join(workspace, '.pi-pocket-real-task-acceptance');
    const project = options.projectPath;
    requireThat(path.isAbsolute(project) && path.resolve(project) === project
      && path.dirname(project) === dedicated
      && /^[A-Za-z0-9][A-Za-z0-9_-]{7,79}$/.test(path.basename(project))
      && project !== repo && project !== workspace && project !== path.parse(project).root, 'isolation_rejected');
    const rootStat = await lstat(dedicated), projectStat = await lstat(project);
    requireThat(rootStat.isDirectory() && !rootStat.isSymbolicLink() && (rootStat.mode & 0o022) === 0
      && projectStat.isDirectory() && !projectStat.isSymbolicLink() && ownedPrivate(projectStat)
      && await realpath(dedicated) === dedicated && await realpath(project) === project, 'isolation_rejected');
    await access(project, constants.W_OK | constants.R_OK | constants.X_OK);
    const marker = await readRegular(path.join(project, MARKER_FILE), 256, 'isolation_rejected', true);
    requireThat(marker === options.marker || marker === options.marker + '\n', 'isolation_rejected');
    const entries = (await readdir(project)).sort();
    const allowed = initial ? [MARKER_FILE] : [MARKER_FILE, 'input.txt', 'output.txt'].sort();
    requireThat(JSON.stringify(entries) === JSON.stringify(allowed), 'isolation_rejected');
    return project;
  } catch (error) {
    if (error instanceof Failure) throw error;
    fail('isolation_rejected');
  }
}
async function loadToken(tokenPath, project) {
  requireThat(path.isAbsolute(tokenPath) && path.resolve(tokenPath) === tokenPath
    && !tokenPath.startsWith(project + path.sep), 'token_file_rejected');
  // Do not inspect a credential until mode/owner/type checks passed on its handle.
  const value = (await readRegular(tokenPath, 4096, 'token_file_rejected', true)).trim();
  requireThat(/^[\x21-\x7e]{16,4096}$/.test(value), 'token_file_rejected');
  return value;
}
async function createChallenge(project) {
  requireThat(!reported, 'uncertain');
  const value = randomBytes(24).toString('hex');
  const input = `read_value=${value}\n`, output = `result=${value}\n`;
  for (const [name, content] of [['input.txt', input], ['output.txt', INITIAL_OUTPUT]]) {
    let file;
    try {
      file = await open(path.join(project, name), constants.O_WRONLY | constants.O_CREAT
        | constants.O_EXCL | constants.O_NOFOLLOW, 0o600);
      await file.writeFile(content, 'utf8');
    } catch { fail('isolation_rejected'); }
    finally { await file?.close(); }
  }
  return { value, input, output };
}

function request(base, token, route, { method = 'GET', body } = {}) {
  requireThat(!reported, 'uncertain');
  return new Promise((resolve, reject) => {
    const payload = body === undefined ? undefined : JSON.stringify(body);
    const req = (base.protocol === 'https:' ? https : http).request(new URL(route, base), {
      method, agent: false, rejectUnauthorized: true, headers: { Authorization: `Bearer ${token}`,
        ...(payload ? { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload) } : {}) },
    }, response => {
      if (response.statusCode !== 200) {
        response.resume();
        reject(new Failure(response.statusCode === 401 || response.statusCode === 403
          ? 'authentication_failed' : 'bridge_rejected'));
        return;
      }
      let size = 0;
      const chunks = [];
      response.on('data', chunk => {
        size += chunk.length;
        if (size > MAX_BYTES) req.destroy(new Failure('protocol_rejected'));
        else chunks.push(chunk);
      });
      response.on('aborted', () => reject(new Failure('uncertain')));
      response.on('error', () => reject(new Failure('uncertain')));
      response.on('end', () => {
        try { resolve(JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(Buffer.concat(chunks)))); }
        catch { reject(new Failure('protocol_rejected')); }
      });
    });
    const timer = setTimeout(() => req.destroy(new Failure('uncertain')), HTTP_TIMEOUT_MS);
    dispose = () => req.destroy(new Failure('uncertain'));
    req.on('close', () => clearTimeout(timer));
    req.on('error', error => reject(error instanceof Failure ? error : new Failure('uncertain')));
    req.end(payload);
  });
}

// RFC 6455 client frames: all lengths supported, always independently masked.
function clientFrame(opcode, payload = Buffer.alloc(0), fin = true) {
  const bytes = Buffer.isBuffer(payload) ? payload : Buffer.from(payload);
  requireThat(bytes.length <= MAX_BYTES && (opcode < 8 || (fin && bytes.length <= 125)), 'protocol_rejected');
  const extra = bytes.length < 126 ? 0 : bytes.length <= 65535 ? 2 : 8;
  const offset = 2 + extra, frame = Buffer.alloc(offset + 4 + bytes.length);
  frame[0] = (fin ? 0x80 : 0) | opcode;
  frame[1] = 0x80 | (extra === 0 ? bytes.length : extra === 2 ? 126 : 127);
  if (extra === 2) frame.writeUInt16BE(bytes.length, 2);
  if (extra === 8) frame.writeBigUInt64BE(BigInt(bytes.length), 2);
  const mask = randomBytes(4);
  mask.copy(frame, offset);
  for (let i = 0; i < bytes.length; i++) frame[offset + 4 + i] = bytes[i] ^ mask[i % 4];
  return frame;
}
class FrameDecoder {
  constructor({ text, ping = () => {}, close = () => {}, expectMasked = false }) {
    Object.assign(this, { text, ping, close, expectMasked });
    this.buffer = Buffer.alloc(0); this.parts = null; this.partBytes = 0; this.closed = false;
  }
  push(chunk) {
    if (this.closed) return;
    this.buffer = Buffer.concat([this.buffer, chunk]);
    requireThat(this.buffer.length <= 2 * MAX_BYTES + 32, 'protocol_rejected');
    while (this.buffer.length >= 2) {
      const b = this.buffer, fin = (b[0] & 0x80) !== 0, opcode = b[0] & 15;
      const masked = (b[1] & 0x80) !== 0, lengthCode = b[1] & 127;
      requireThat((b[0] & 0x70) === 0 && masked === this.expectMasked
        && [0, 1, 8, 9, 10].includes(opcode), 'protocol_rejected');
      let length = lengthCode, offset = 2;
      if (lengthCode === 126) {
        if (b.length < 4) return;
        length = b.readUInt16BE(2); offset = 4;
        requireThat(length >= 126, 'protocol_rejected');
      } else if (lengthCode === 127) {
        if (b.length < 10) return;
        const long = b.readBigUInt64BE(2);
        requireThat(long > 65535n && long <= BigInt(MAX_BYTES), 'protocol_rejected');
        length = Number(long); offset = 10;
      }
      requireThat(length <= MAX_BYTES && (opcode < 8 || (fin && length <= 125)), 'protocol_rejected');
      const maskOffset = offset;
      if (masked) offset += 4;
      if (b.length < offset + length) return;
      let payload = b.subarray(offset, offset + length);
      if (masked) payload = Buffer.from(payload.map((v, i) => v ^ b[maskOffset + i % 4]));
      this.buffer = b.subarray(offset + length);
      if (opcode === 8) {
        requireThat(length !== 1, 'protocol_rejected');
        this.closed = true; this.close(); return;
      }
      if (opcode === 9) { this.ping(payload); continue; }
      if (opcode === 10) continue;
      if (opcode === 1) {
        requireThat(this.parts === null, 'protocol_rejected');
        this.parts = []; this.partBytes = 0;
      } else requireThat(this.parts !== null, 'protocol_rejected');
      this.partBytes += payload.length;
      requireThat(this.partBytes <= MAX_BYTES, 'protocol_rejected');
      this.parts.push(payload);
      if (fin) {
        let text;
        try { text = new TextDecoder('utf-8', { fatal: true }).decode(Buffer.concat(this.parts)); }
        catch { fail('protocol_rejected'); }
        this.parts = null; this.partBytes = 0; this.text(text);
        if (this.closed) return;
      }
    }
  }
}
function textContent(content) {
  return typeof content === 'string' ? content : Array.isArray(content)
    ? content.filter(part => part?.type === 'text' && typeof part.text === 'string').map(part => part.text).join('\n') : '';
}
function terminalFailure(message) {
  const reason = message.stopReason;
  const error = typeof message.errorMessage === 'string' ? message.errorMessage.toLowerCase() : '';
  if (reason === 'aborted' || reason === 'cancelled' || reason === 'canceled') return 'assistant_aborted';
  if (reason === 'length') return 'assistant_length_limit';
  if (reason === 'deferred') return 'assistant_deferred';
  if (reason === 'error' || error) {
    if (/auth|unauthor|forbidden|\b40[13]\b|api.?key/.test(error)) return 'provider_authentication';
    if (/quota|billing|credit|rate.?limit|\b429\b/.test(error)) return 'provider_quota_or_rate_limit';
    if (/timeout|timed out|network|connection|unreachable|\b50[239]\b/.test(error)) return 'provider_unavailable';
    return 'provider_error';
  }
  return null;
}
function idleState(state) {
  return state?.isStreaming === false && !state.isCompacting
    && (state.pendingMessageCount ?? 0) === 0
    && (!state.steeringMessages || Array.isArray(state.steeringMessages) && state.steeringMessages.length === 0)
    && (!state.followUpMessages || Array.isArray(state.followUpMessages) && state.followUpMessages.length === 0);
}

function runTask(options, token, sessionId, challenge) {
  requireThat(!reported, 'uncertain');
  return new Promise((resolve, reject) => {
    const target = new URL('/api/v1/events', options.base);
    target.searchParams.set('sessionId', sessionId);
    // Deliberately omit since: no replay/history is accepted as this run's evidence.
    const key = randomBytes(16).toString('base64');
    const stateId = randomUUID(), promptId = randomUUID();
    let socket, decoder, finished = false, hello = false, sent = false, lastSeq = -1;
    let finalAssistant = null, assistantFailure = null, started = false;
    const tools = new Map();
    let nextTool = 0;
    const toolOrder = ['read', 'edit', 'bash'];
    const timer = setTimeout(() => finish(new Failure('uncertain')), TASK_TIMEOUT_MS);
    const req = (target.protocol === 'https:' ? https : http).request(target, {
      agent: false, rejectUnauthorized: true, headers: { Authorization: `Bearer ${token}`, Connection: 'Upgrade', Upgrade: 'websocket',
        'Sec-WebSocket-Version': '13', 'Sec-WebSocket-Key': key },
    });
    function finish(error) {
      if (finished) return;
      finished = true; if (decoder) decoder.closed = true;
      clearTimeout(timer); socket?.destroy(); req.destroy();
      error ? reject(error instanceof Failure ? error : new Failure('uncertain')) : resolve();
    }
    dispose = () => finish(new Failure('uncertain'));
    function send(record, id) {
      requireThat(socket && !finished, 'uncertain');
      socket.write(clientFrame(1, JSON.stringify({ type: 'rpc', id, record })));
    }
    function matchesFile(arg, filename) {
      return typeof arg === 'string' && (arg === filename || arg === path.join(options.projectPath, filename));
    }
    function onEvent(raw) {
      let event;
      try { event = JSON.parse(raw); } catch { fail('protocol_rejected'); }
      requireThat(event && typeof event === 'object' && event.sessionId === sessionId, 'protocol_rejected');
      if (event.type === 'hello') {
        requireThat(!hello && event.protocolVersion === 1 && Number.isSafeInteger(event.seq) && event.seq >= 0, 'protocol_rejected');
        hello = true; lastSeq = event.seq; stages.websocket = true;
        send({ type: 'get_state' }, stateId);
        return;
      }
      // P2 bridges send an authoritative, unsequenced dialog snapshot after hello.
      // This real-tool acceptance never approves extension requests: fail closed
      // if an extension asks for interaction instead of silently hanging/replaying.
      if (event.type === 'extension_ui_pending') {
        requireThat(hello && Array.isArray(event.items) && event.items.length === 0, 'tool_policy_failed');
        return;
      }
      requireThat(hello && Number.isSafeInteger(event.seq) && event.seq > lastSeq, 'protocol_rejected');
      lastSeq = event.seq;
      if (event.type === 'resync_required' || event.type === 'process_exited') fail('uncertain');
      requireThat(event.type === 'rpc' && typeof event.settled === 'boolean' && event.record
        && typeof event.record.type === 'string', 'protocol_rejected');
      const record = event.record;
      if (record.type === 'response' && record.id === stateId) {
        requireThat(!sent && record.command === 'get_state' && record.success === true
          && event.settled === true && idleState(record.data)
          && typeof record.data.model?.id === 'string' && typeof record.data.model?.provider === 'string', 'bridge_rejected');
        sent = true;
        send({ type: 'prompt', message: [
          'Perform this tiny real-tool acceptance task in the current isolated project only.',
          'Use exactly these three tool calls, sequentially, without other tools or retries:',
          '1. read input.txt. It contains one line read_value=VALUE; obtain VALUE from the file, not from this prompt.',
          '2. edit output.txt using oldText "result=WAITING\\n" and newText "result=VALUE\\n", substituting that exact VALUE.',
          '3. bash with command exactly pwd (no flags, shell operators, cd, or other commands).',
          'Do not access any other path, configuration, network, credentials or provider settings.',
          `After all three tools succeed, reply with only ${ANSWER}. On tool failure stop; do not retry.`,
        ].join('\n') }, promptId);
        return;
      }
      if (!sent) return;
      if (record.type === 'response' && record.id === promptId) {
        if (record.uncertain === true) fail('uncertain');
        requireThat(!stages.promptAccepted && record.command === 'prompt' && record.success === true, 'prompt_rejected');
        stages.promptAccepted = true; // Acceptance is NOT completion.
      }
      if (record.type === 'agent_start') { requireThat(!started, 'protocol_rejected'); started = true; }
      if (record.type === 'tool_execution_start') {
        requireThat(started && nextTool < 3 && tools.size === nextTool
          && record.toolName === toolOrder[nextTool]
          && typeof record.toolCallId === 'string' && !tools.has(record.toolCallId), 'tool_policy_failed');
        // A previous start without a successful end cannot permit the next tool.
        requireThat(nextTool === 0 || stages[toolOrder[nextTool - 1]], 'tool_policy_failed');
        const args = record.args;
        requireThat(args && typeof args === 'object', 'tool_policy_failed');
        if (record.toolName === 'read') requireThat(matchesFile(args.path, 'input.txt')
          && Object.keys(args).every(k => ['path', 'offset', 'limit'].includes(k)), 'tool_policy_failed');
        if (record.toolName === 'edit') requireThat(matchesFile(args.path, 'output.txt')
          && args.oldText === INITIAL_OUTPUT && args.newText === challenge.output
          && Object.keys(args).every(k => ['path', 'oldText', 'newText'].includes(k)), 'tool_policy_failed');
        if (record.toolName === 'bash') requireThat(args.command === 'pwd'
          && (args.timeout === undefined || Number.isFinite(args.timeout) && args.timeout > 0 && args.timeout <= 30)
          && Object.keys(args).every(k => ['command', 'timeout'].includes(k)), 'tool_policy_failed');
        tools.set(record.toolCallId, { name: record.toolName, ended: false }); nextTool++;
      }
      if (record.type === 'tool_execution_end') {
        const tool = tools.get(record.toolCallId);
        requireThat(tool && !tool.ended && tool.name === record.toolName, 'tool_policy_failed');
        const result = record.result;
        const text = textContent(result?.content);
        // Never print a raw tool/provider error, even on malformed input.
        if (/timed?\s*out|timeout/i.test(text) || result?.details?.timedOut === true) fail('uncertain');
        requireThat(record.isError === false && result && result.isError !== true, 'tool_failed');
        if (tool.name === 'read') requireThat(text.includes(challenge.input.trim()), 'tool_failed');
        if (tool.name === 'bash') requireThat(text.trim() === options.projectPath
          && (result.details?.exitCode === undefined || result.details.exitCode === 0), 'tool_failed');
        tool.ended = true; stages[tool.name] = true;
      }
      if (record.type === 'message_end' && record.message?.role === 'assistant') {
        finalAssistant = record.message;
        assistantFailure = terminalFailure(record.message) || assistantFailure;
      }
      if (record.type === 'agent_settled' && event.settled === true) {
        stages.settled = true;
        requireThat(stages.promptAccepted && started, 'protocol_rejected');
        if (assistantFailure) fail(assistantFailure);
        requireThat(finalAssistant?.stopReason === 'stop', 'assistant_incomplete');
        stages.assistantTerminal = true;
        requireThat(nextTool === 3 && stages.read && stages.edit && stages.bash, 'tool_failed');
        requireThat(textContent(finalAssistant.content).trim() === ANSWER, 'answer_missing');
        stages.answerMarker = true;
        finish();
      }
    }
    decoder = new FrameDecoder({
      text: raw => { try { onEvent(raw); } catch (error) { finish(error); } },
      ping: payload => { if (!finished) socket.write(clientFrame(10, payload)); },
      close: () => finish(new Failure('uncertain')),
    });
    req.on('upgrade', (response, stream, head) => {
      socket = stream;
      const expected = createHash('sha1').update(key + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64');
      if (finished) { stream.destroy(); return; }
      if (response.statusCode !== 101 || response.headers['sec-websocket-accept'] !== expected
        || response.headers.upgrade?.toLowerCase() !== 'websocket'
        || !response.headers.connection?.toLowerCase().split(/\s*,\s*/).includes('upgrade')
        || response.headers['sec-websocket-extensions']) return finish(new Failure('protocol_rejected'));
      socket.on('data', chunk => { if (!finished) { try { decoder.push(chunk); } catch (error) { finish(error); } } });
      socket.on('error', () => finish(new Failure('uncertain')));
      socket.on('end', () => finish(new Failure('uncertain')));
      socket.on('close', () => finish(new Failure('uncertain')));
      if (head.length) { try { decoder.push(head); } catch (error) { finish(error); } }
    });
    req.on('response', response => {
      response.resume();
      finish(new Failure([401, 403].includes(response.statusCode) ? 'authentication_failed' : 'bridge_rejected'));
    });
    req.on('error', () => finish(new Failure('uncertain')));
    req.end();
  });
}

function framingSelfTest() {
  // Synthetic bytes ONLY test RFC framing, never a substitute inference fixture.
  const unmask = frame => {
    const extra = (frame[1] & 127) === 126 ? 2 : (frame[1] & 127) === 127 ? 8 : 0;
    const offset = 2 + extra, mask = frame.subarray(offset, offset + 4);
    const payload = frame.subarray(offset + 4);
    const header = Buffer.from(frame.subarray(0, offset)); header[1] &= 0x7f;
    return Buffer.concat([header, Buffer.from(payload.map((v, i) => v ^ mask[i % 4]))]);
  };
  for (const size of [0, 1, 125, 126, 65535, 65536, MAX_BYTES]) {
    const text = 'a'.repeat(size), client = clientFrame(1, text);
    let received = null;
    const outgoing = new FrameDecoder({ text: value => { received = value; }, expectMasked: true });
    for (let i = 0; i < client.length; i += 8191) outgoing.push(client.subarray(i, i + 8191));
    assert.equal(received, text);
    received = null;
    const incoming = new FrameDecoder({ text: value => { received = value; } });
    const server = unmask(client);
    for (let i = 0; i < server.length; i += 8191) incoming.push(server.subarray(i, i + 8191));
    assert.equal(received, text);
  }
  let text = null, ping = null, closed = false;
  const utf8 = Buffer.from('分片✅');
  const decoder = new FrameDecoder({ text: value => { text = value; },
    ping: value => { ping = value.toString(); }, close: () => { closed = true; } });
  const fragmented = Buffer.concat([
    unmask(clientFrame(1, utf8.subarray(0, 1), false)), unmask(clientFrame(9, 'ping')),
    unmask(clientFrame(0, utf8.subarray(1))), unmask(clientFrame(10, 'pong')),
  ]);
  for (const byte of fragmented) decoder.push(Buffer.from([byte]));
  assert.equal(text, '分片✅'); assert.equal(ping, 'ping');
  decoder.push(unmask(clientFrame(8))); assert.equal(closed, true);
  const rejected = bytes => assert.throws(() => new FrameDecoder({ text: () => {} }).push(bytes), Failure);
  rejected(clientFrame(1, 'masked server'));
  rejected(Buffer.from([0x80, 0])); // orphan continuation
  rejected(Buffer.from([0x09, 0])); // fragmented control frame
  rejected(Buffer.from([0x82, 0])); // binary event
  rejected(Buffer.from([0xc1, 0])); // reserved bit
  rejected(Buffer.from([0x81, 126, 0, 1, 0])); // noncanonical length
  rejected(Buffer.from([0x81, 127, 0x80, 0, 0, 0, 0, 0, 0, 0])); // > safe bound
  rejected(Buffer.from([0x81, 1, 0xff])); // invalid UTF-8
  rejected(Buffer.from([0x88, 1, 0])); // invalid close payload length
  return { framing: true };
}

async function main() {
  const options = parseArgs(process.argv.slice(2));
  if (options.selfTest) {
    try { report('framing_only', framingSelfTest()); } catch { report('self_test_failed', { framing: false }); }
    return;
  }
  const project = await validateIsolation(options, true); stages.isolation = true;
  const token = await loadToken(options.tokenPath, project); stages.tokenPrivate = true;
  requireThat((await request(options.base, token, '/health')).status === 'ok', 'bridge_rejected');
  const info = await request(options.base, token, '/api/v1/info');
  requireThat(info.protocolVersion === 1 && typeof info.piVersion === 'string'
    && /^\d+\.\d+\.\d+/.test(info.piVersion), 'bridge_rejected');
  const projects = (await request(options.base, token, '/api/v1/projects')).projects;
  requireThat(Array.isArray(projects) && projects.length === 1 && projects[0].id === options.projectId
    && projects[0].path === project, 'isolation_rejected');
  const sessions = await request(options.base, token,
    `/api/v1/sessions?projectId=${encodeURIComponent(options.projectId)}&limit=100`);
  // Fail closed on pagination: do not risk switching an unseen active process.
  requireThat(Array.isArray(sessions.sessions) && !sessions.nextCursor
    && sessions.sessions.every(session => session.active === false), 'bridge_rejected');
  stages.bridge = true;
  await validateIsolation(options, true);
  const challenge = await createChallenge(project);
  const session = await request(options.base, token, '/api/v1/sessions', {
    method: 'POST', body: { projectId: options.projectId },
  });
  requireThat(session.projectId === options.projectId
    && typeof session.sessionId === 'string' && /^[0-9a-f-]{36}$/i.test(session.sessionId), 'protocol_rejected');
  stages.session = true;
  await runTask(options, token, session.sessionId, challenge);
  dispose = () => {};
  await validateIsolation(options, false);
  requireThat(await readRegular(path.join(project, 'input.txt'), 4096, 'file_assertion_failed') === challenge.input
    && await readRegular(path.join(project, 'output.txt'), 4096, 'file_assertion_failed') === challenge.output, 'file_assertion_failed');
  stages.fileAssertion = true;
  report('passed');
}
main().catch(error => report(error instanceof Failure ? error.classification : 'local_failure'));
