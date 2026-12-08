#!/usr/bin/env python3
"""No provider/network dependency: native RPC framing/lifecycle test double."""
import json
import os
import sys
import threading
import time
import uuid

if '--version' in sys.argv:
    print('1.8.0')
    sys.exit(0)
path = sys.argv[sys.argv.index('--session') + 1]
lock = threading.Lock()
history_lock = threading.Lock()
working = False
entries = []
native_id = None

def emit(value):
    with lock:
        sys.stdout.write(json.dumps(value, separators=(',', ':')) + '\n')
        sys.stdout.flush()

def run_task(record):
    global working
    time.sleep(0.3)
    emit({'type': 'agent_start'})
    emit({'type': 'message_update', 'assistantMessageEvent': {'type': 'text_delta', 'delta': 'fixture answer'}})
    with history_lock:
        entry = {'type': 'message', 'id': str(uuid.uuid4()),
                 'parentId': entries[-1]['id'] if entries else None,
                 'timestamp': '2026-01-01T00:00:00Z',
                 'message': {'role': 'assistant', 'content': [{'type': 'text', 'text': 'fixture answer'}]}}
        with open(path, 'a') as stream:
            stream.write(json.dumps(entry) + '\n')
        entries.append(entry)
    emit({'type': 'agent_end'})
    # agent_end is deliberately NOT enough to permit idle shutdown/switch.
    time.sleep(0.4)
    working = False
    emit({'type': 'agent_settled'})

os.makedirs(os.path.dirname(path), exist_ok=True)
if not os.path.exists(path):
    with open(path, 'w') as stream:
        stream.write(json.dumps({'type': 'session', 'id': str(uuid.uuid4()), 'version': 3}) + '\n')
with open(path) as stream:
    saved = [json.loads(line) for line in stream if line.strip()]
native_id = saved[0]['id']
entries = saved[1:]
for line in sys.stdin:
    record = json.loads(line)
    kind = record['type']
    if kind == 'get_state':
        emit({'type': 'response', 'command': kind, 'id': record['id'], 'success': True, 'data': {'isStreaming': working, 'pendingMessageCount': 0}})
    elif kind == 'get_session_stats':
        with history_lock:
            data = {'sessionFile': path, 'sessionId': native_id,
                    'totalMessages': sum(e['type'] == 'message' for e in entries)}
        emit({'type': 'response', 'command': kind, 'id': record['id'], 'success': True, 'data': data})
    elif kind == 'get_entries':
        with history_lock:
            anchor = next((i for i, e in enumerate(entries) if e['id'] == record.get('since')), None)
            data = {'entries': entries[anchor + 1:] if anchor is not None else entries[:],
                    'leafId': entries[-1]['id'] if entries else None}
        emit({'type': 'response', 'command': kind, 'id': record['id'], 'success': True, 'data': data})
    elif kind == 'extension_ui_response':
        # Protocol test double only: report exactly what reached stdin, not inference.
        emit({'type': 'fixture_ui_received', 'record': record})
    elif kind == 'get_commands':
        emit({'type': 'response', 'command': kind, 'id': record['id'], 'success': True,
              'data': {'path': '/private/top', 'commands': [
                  {'name': 'skill:demo', 'description': 'Demo', 'source': 'skill',
                   'sourceInfo': {'path': '/private/skill'}, 'path': '/private/file'},
                  {'name': 'bad', 'source': 'unsupported'}]}})
    elif kind == 'prompt' and record.get('message') == 'fixture-handled':
        # Extension-handled prompts can complete without any agent lifecycle events.
        emit({'type': 'response', 'command': kind, 'id': record['id'], 'success': True,
              'data': {'disposition': 'handled'}})
    elif kind == 'prompt' and record.get('message') == 'fixture-ui':
        emit({'type': 'response', 'command': kind, 'id': record['id'], 'success': True,
              'data': {'disposition': 'handled'}})
        for request in [
            {'id': 'ui-select', 'method': 'select', 'title': 'Select', 'options': ['A', 'B']},
            {'id': 'ui-confirm', 'method': 'confirm', 'title': 'Confirm', 'message': 'Sure?'},
            {'id': 'ui-input', 'method': 'input', 'title': 'Input', 'placeholder': 'Text'},
            {'id': 'ui-editor', 'method': 'editor', 'title': 'Editor', 'prefill': 'Draft'},
            {'id': 'ui-expired', 'method': 'input', 'title': 'Expired', 'timeout': 0},
            {'id': 'ui-notify', 'method': 'notify', 'message': 'Notice', 'notifyType': 'warning'},
            {'id': 'ui-status', 'method': 'setStatus', 'statusKey': 'key', 'statusText': 'Busy'},
            {'id': 'ui-widget', 'method': 'setWidget', 'widgetKey': 'key', 'widgetLines': ['Line']},
            {'id': 'ui-title', 'method': 'setTitle', 'title': 'Title'},
            {'id': 'ui-text', 'method': 'set_editor_text', 'text': 'Text'},
        ]:
            emit(dict(request, type='extension_ui_request', secretPath='/private/drop'))
            time.sleep(0.01)  # Exercise frames without intentionally overflowing live replay.
    elif kind == 'prompt':
        working = True
        emit({'type': 'response', 'command': kind, 'id': record['id'], 'success': True})
        threading.Thread(target=run_task, args=(record,), daemon=True).start()
    elif kind == 'exit_fixture':
        sys.exit(7)
    else:
        emit({'type': 'response', 'command': kind, 'id': record['id'], 'success': True, 'data': {}})
