/**
 * Explicit, reviewed history stimulus for INSTALLED REAL Pi. No inference, tool
 * execution, network, provider configuration, credentials or arbitrary file I/O.
 * All mutations use the inspected installed SessionManager implementation.
 *
 * TEST-ONLY escape hatch: ctx.sessionManager is typed ReadonlySessionManager in
 * the extension API. Installed runner.js exposes its actual SessionManager
 * object unchanged. This fixture intentionally casts that object and checks the
 * needed methods at runtime; this is not an assertion that the readonly extension
 * contract grants mutations to ordinary extensions. Never install globally.
 *
 * Installed _persist() flushes when any user OR assistant entry exists. A user
 * entry is enough: no fabricated assistant or agent inference events are needed.
 * Seed data are synthetic HISTORY stimulus, never evidence of model/tool success.
 */
import type { ExtensionAPI, SessionManager } from '@earendil-works/pi-coding-agent';
import path from 'node:path';
import { lstatSync } from 'node:fs';

const PNG = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jRZkAAAAASUVORK5CYII=';
const NAME = 'Pocket native history acceptance';

export default function (pi: ExtensionAPI) {
  let manager: SessionManager | undefined;
  let oldLeaf: string | undefined;
  let seeded = false;
  let switched = false;
  let cleared = false;
  function actual(value: unknown): SessionManager {
    const candidate = value as SessionManager;
    for (const method of ['appendMessage', 'appendCompaction', 'appendSessionInfo',
      'appendCustomEntry', 'branch', 'resetLeaf', 'getLeafId', 'getEntries', 'getSessionFile']) {
      if (typeof (candidate as unknown as Record<string, unknown>)[method] !== 'function') {
        throw new Error('Native history API unavailable');
      }
    }
    return candidate;
  }
  pi.registerCommand('pocket-native-history-seed', {
    description: 'Seed isolated native history branches without inference (acceptance only)',
    handler: async (_args, ctx) => {
      if (seeded || !ctx.isIdle() || ctx.sessionManager.getEntries().some(e => e.type === 'message')) {
        throw new Error('Native history state rejected');
      }
      manager = actual(ctx.sessionManager);
      const sessionFile = manager.getSessionFile();
      const runRoot = path.dirname(ctx.cwd);
      if (!path.isAbsolute(ctx.cwd) || path.basename(ctx.cwd) !== 'project'
        || !/^native-history-[A-Za-z0-9]+$/.test(path.basename(runRoot))
        || !sessionFile || path.dirname(sessionFile) !== path.join(runRoot, 'sessions', 'native-history-isolated')
        || !/^[0-9a-f-]{36}\.jsonl$/i.test(path.basename(sessionFile))) {
        throw new Error('Native history isolation rejected');
      }
      const user = (text: string) => manager!.appendMessage({ role: 'user', content: text, timestamp: Date.now() });
      const root = user('POCKET_HISTORY_ROOT');
      const persisted = lstatSync(sessionFile);
      if (!persisted.isFile() || persisted.isSymbolicLink() || persisted.size === 0) {
        throw new Error('Native user history not persisted');
      }
      oldLeaf = user('POCKET_HISTORY_OLD_BRANCH');
      manager.appendCustomEntry('pocket-history-old-metadata', { acceptance: true });
      manager.branch(root);
      user('POCKET_HISTORY_PRECOMPACTION_RAW');
      const kept = user('POCKET_HISTORY_ACTIVE_BRANCH');
      manager.appendCompaction('POCKET_HISTORY_SUMMARY_NOT_A_RAW_MESSAGE', kept, 17);
      manager.appendMessage({
        role: 'toolResult', toolCallId: 'pocket-history-image-call', toolName: 'history_stimulus',
        content: [{ type: 'text', text: 'POCKET_HISTORY_TOOL_IMAGE' },
          { type: 'image', data: PNG, mimeType: 'image/png' },
          { type: 'image', data: PNG, mimeType: 'image/png' }],
        isError: false, timestamp: Date.now(),
      });
      // Name and metadata form the live tail; raw history must still follow its
      // parents to messages rather than treating disk-last metadata as a message.
      pi.setSessionName(NAME);
      manager.appendCustomEntry('pocket-history-active-metadata', { acceptance: true });
      if (!manager.getSessionFile() || !manager.getLeafId()) throw new Error('Native history not persisted');
      seeded = true;
      ctx.ui.notify('POCKET_NATIVE_HISTORY_SEEDED', 'info');
    },
  });
  pi.registerCommand('pocket-native-history-old-leaf', {
    description: 'Move isolated live leaf without disk append (acceptance only)',
    handler: async (_args, ctx) => {
      if (!seeded || switched || !manager || !oldLeaf || actual(ctx.sessionManager) !== manager || !ctx.isIdle()) {
        throw new Error('Native history state rejected');
      }
      manager.branch(oldLeaf);
      if (manager.getLeafId() !== oldLeaf) throw new Error('Native history leaf mismatch');
      switched = true;
      ctx.ui.notify('POCKET_NATIVE_HISTORY_OLD_LEAF', 'info');
    },
  });
  pi.registerCommand('pocket-native-history-reset', {
    description: 'Reset isolated live leaf to null (acceptance only)',
    handler: async (_args, ctx) => {
      if (!switched || cleared || !manager || actual(ctx.sessionManager) !== manager || !ctx.isIdle()) {
        throw new Error('Native history state rejected');
      }
      manager.resetLeaf();
      if (manager.getLeafId() !== null) throw new Error('Native history leaf mismatch');
      cleared = true;
      ctx.ui.notify('POCKET_NATIVE_HISTORY_RESET', 'info');
    },
  });
}
