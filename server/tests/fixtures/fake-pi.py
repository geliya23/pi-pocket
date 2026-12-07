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
working = False

def emit(value):
    with lock:
        sys.stdout.write(json.dumps(value, separators=(',', ':')) + '\n')
        sys.stdout.flush()

def run_task(record):
    global working
    time.sleep(0.3)
    emit({'type': 'agent_start'})
    emit({'type': 'message_update', 'assistantMessageEvent': {'type': 'text_delta', 'delta': 'fixture answer'}})
    with open(path, 'a') as stream:
        stream.write(json.dumps({'type': 'message', 'id': str(uuid.uuid4()), 'timestamp': '2026-01-01T00:00:00Z', 'message': {'role': 'assistant', 'content': [{'type': 'text', 'text': 'fixture answer'}]}}) + '\n')
    emit({'type': 'agent_end'})
    # agent_end is deliberately NOT enough to permit idle shutdown/switch.
    time.sleep(0.4)
    working = False
    emit({'type': 'agent_settled'})

os.makedirs(os.path.dirname(path), exist_ok=True)
if not os.path.exists(path):
    with open(path, 'w') as stream:
        stream.write(json.dumps({'type': 'session', 'id': str(uuid.uuid4()), 'version': 3}) + '\n')
for line in sys.stdin:
    record = json.loads(line)
    kind = record['type']
    if kind == 'get_state':
        emit({'type': 'response', 'command': kind, 'id': record['id'], 'success': True, 'data': {'isStreaming': working, 'pendingMessageCount': 0}})
    elif kind == 'prompt':
        working = True
        emit({'type': 'response', 'command': kind, 'id': record['id'], 'success': True})
        threading.Thread(target=run_task, args=(record,), daemon=True).start()
    elif kind == 'exit_fixture':
        sys.exit(7)
    else:
        emit({'type': 'response', 'command': kind, 'id': record['id'], 'success': True, 'data': {}})
