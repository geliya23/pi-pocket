#!/usr/bin/env node
/**
 * Run the INSTALLED REAL Pi CLI's nine-method RPC UI subprotocol, not an LLM.
 * Uses a new workspace-local home, agent-dir, project and sessions. It never reads
 * root Pi/provider config, copies credentials, supplies API keys, calls a model,
 * invokes tools or modifies the production bridge. PI_OFFLINE disables Pi startup
 * catalog/version network. Only our explicit, side-effect-free extension loads.
 *
 * node scripts/native_ui_acceptance.mjs --pi-command /absolute/path/to/pi
 * Evidence is retained in a new workspace .state/pi-native-ui-<run> directory.
 * Output is safe booleans/classification only. Success is native-Pi UI evidence,
 * NOT bridge/Android or model-inference evidence. CLI commands are auto-answered
 * only inside this deliberately isolated acceptance process, never production UI.
 */
import { spawn } from 'node:child_process';
import { mkdtemp, mkdir } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { createInterface } from 'node:readline';

const stages = { realPi: false, discovery: false, select: false, confirm: false,
  cancel: false, input: false, editor: false, notify: false, setStatus: false,
  setWidget: false, setTitle: false, setEditorText: false, clears: false,
  callbackResults: false, handled: false, modelInference: false };
let child, reader, timer, done = false;
let exitCode = 1;
const safeClasses = new Set(['native_ui_passed', 'invalid_arguments', 'native_ui_failed', 'timeout', 'unexpected_inference', 'process_exited', 'invalid_protocol']);
const seen = new Set();
let clearedStatus = false, clearedWidget = false;
function finish(classification) {
  if (done) return;
  done = true;
  clearTimeout(timer);
  reader?.close();
  child?.stdin.end();
  // The process has no tools/MCP and this extension never spawns children.
  child?.kill('SIGTERM');
  if (child && child.exitCode === null) {
    const force = setTimeout(() => child.kill('SIGKILL'), 2_000);
    force.unref();
    child.once('exit', () => clearTimeout(force));
  }
  const safe = safeClasses.has(classification) ? classification : 'native_ui_failed';
  exitCode = safe === 'native_ui_passed' ? 0 : 1;
  process.exitCode = exitCode;
  console.log(JSON.stringify({ stages, passed: exitCode === 0, classification: safe }));
}
function requireThat(condition) { if (!condition) throw new Error('invalid_protocol'); }
function send(value) {
  requireThat(child && !done && child.stdin.writable);
  child.stdin.write(JSON.stringify(value) + '\n');
}
function checkComplete() {
  stages.clears = clearedStatus && clearedWidget;
  if (stages.handled && stages.callbackResults && stages.clears
      && Object.entries(stages).every(([key, value]) => key === 'modelInference' || value)) finish('native_ui_passed');
}
function record(r) {
  requireThat(r && typeof r.type === 'string');
  if (['agent_start', 'tool_execution_start'].includes(r.type)
      || r.type === 'message_start' && r.message?.role === 'assistant') {
    stages.modelInference = true;
    finish('unexpected_inference'); return;
  }
  if (r.type === 'response') {
    requireThat(r.success === true);
    if (r.id === 'native-state') {
      requireThat(r.command === 'get_state' && r.data?.isStreaming === false);
      stages.realPi = true;
      send({ type: 'get_commands', id: 'native-commands' });
    } else if (r.id === 'native-commands') {
      requireThat(r.command === 'get_commands'
        && r.data?.commands?.some(c => c.name === 'pocket-native-ui-acceptance' && c.source === 'extension'));
      stages.discovery = true;
      send({ type: 'prompt', id: 'native-command', message: '/pocket-native-ui-acceptance' });
    } else if (r.id === 'native-command') {
      requireThat(r.command === 'prompt' && r.data?.disposition === 'handled');
      stages.handled = true;
    }
    checkComplete(); return;
  }
  if (r.type !== 'extension_ui_request') return;
  requireThat(typeof r.id === 'string' && r.id.length > 0 && !seen.has(r.id));
  seen.add(r.id);
  requireThat(seen.size <= 20);
  switch (r.method) {
    case 'select':
      requireThat(r.title === 'Pocket select' && r.options?.join(',') === '保留,拒绝');
      stages.select = true; send({ type: 'extension_ui_response', id: r.id, value: '保留' }); break;
    case 'confirm':
      if (r.title === 'Pocket confirm') {
        requireThat(!stages.confirm); stages.confirm = true;
        send({ type: 'extension_ui_response', id: r.id, confirmed: true });
      } else {
        requireThat(r.title === 'Pocket cancel' && !stages.cancel); stages.cancel = true;
        send({ type: 'extension_ui_response', id: r.id, cancelled: true });
      }
      break;
    case 'input':
      requireThat(r.title === 'Pocket input'); stages.input = true;
      send({ type: 'extension_ui_response', id: r.id, value: 'Pocket input value' }); break;
    case 'editor':
      requireThat(r.title === 'Pocket editor' && r.prefill === '原始文本\n第二行'); stages.editor = true;
      send({ type: 'extension_ui_response', id: r.id, value: '修改文本\n第二行' }); break;
    case 'setTitle': requireThat(r.title === 'Pocket native UI acceptance'); stages.setTitle = true; break;
    case 'set_editor_text': requireThat(r.text === 'Pocket UI suggestion'); stages.setEditorText = true; break;
    case 'setStatus':
      requireThat(r.statusKey === 'pocket-acceptance');
      if (r.statusText === undefined) clearedStatus = true;
      else { requireThat(r.statusText === '等待人工交互'); stages.setStatus = true; }
      break;
    case 'setWidget':
      requireThat(r.widgetKey === 'pocket-acceptance');
      if (r.widgetLines === undefined) clearedWidget = true;
      else { requireThat(r.widgetLines?.includes('非模型推理')); stages.setWidget = true; }
      break;
    case 'notify':
      stages.notify = true;
      requireThat(r.message === 'POCKET_NATIVE_UI_PASSED');
      stages.callbackResults = true; break;
    default: throw new Error('invalid_protocol');
  }
  checkComplete();
}
async function main() {
  const args = process.argv.slice(2);
  if (args.length !== 2 || args[0] !== '--pi-command' || !path.isAbsolute(args[1])) return finish('invalid_arguments');
  const repo = path.dirname(path.dirname(fileURLToPath(import.meta.url)));
  const state = path.join(path.dirname(repo), '.state');
  await mkdir(state, { recursive: true, mode: 0o700 });
  const root = await mkdtemp(path.join(state, 'pi-native-ui-'));
  for (const dir of ['home', 'agent', 'project', 'sessions']) await mkdir(path.join(root, dir), { mode: 0o700 });
  child = spawn(args[1], ['--mode', 'rpc', '--agent-dir', path.join(root, 'agent'),
    '--session-dir', path.join(root, 'sessions'), '--no-extensions',
    '--extension', path.join(repo, 'scripts/fixtures/native-ui-acceptance.ts'),
    '--no-skills', '--no-prompt-templates', '--no-themes', '--no-context-files', '--no-tools', '--no-mcp'], {
    cwd: path.join(root, 'project'), stdio: ['pipe', 'pipe', 'pipe'],
    env: { PATH: process.env.PATH, HOME: path.join(root, 'home'), PI_OFFLINE: '1',
      XDG_CONFIG_HOME: path.join(root, 'home'), XDG_CACHE_HOME: path.join(root, 'home'), TERM: 'dumb' },
  });
  // Drain but never print untrusted diagnostics. No tokens/provider config are inherited.
  child.stderr.on('data', () => {});
  child.stdin.on('error', () => finish('process_exited'));
  child.on('error', () => finish('process_exited'));
  child.on('exit', () => { if (!done) finish('process_exited'); });
  reader = createInterface({ input: child.stdout, crlfDelay: Infinity });
  reader.on('line', line => {
    if (done) return;
    try { requireThat(line.length <= 256 * 1024); record(JSON.parse(line)); }
    catch { finish('invalid_protocol'); }
  });
  timer = setTimeout(() => finish('timeout'), 60_000);
  send({ type: 'get_state', id: 'native-state' });
}
process.on('SIGINT', () => finish('native_ui_failed'));
process.on('SIGTERM', () => finish('native_ui_failed'));
main().catch(() => finish('native_ui_failed'));
