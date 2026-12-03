#!/usr/bin/env python3
"""Offline AGY contract fixture; no provider, credential or real tool execution."""
import json
import os
from pathlib import Path
import sys
import threading
import time
import uuid

home = Path(sys.argv[sys.argv.index('--gemini-dir') + 1]).parent
root = home.parent
home.mkdir(parents=True, exist_ok=True)
path = home / 'native-sessions.json'
sessions = json.loads(path.read_text()) if path.exists() else {}
pending = {}
permissions = {}
lock = threading.Lock()
(root / 'pid').write_text(str(os.getpid()))
(root / 'launch.json').write_text(json.dumps({
    'cwd': os.getcwd(), 'args': sys.argv[1:],
    'inheritedSecret': any(k in os.environ for k in ['GEMINI_API_KEY', 'AGY_ADC_AUTH']),
}))


def send(value):
    with lock:
        print(json.dumps({'jsonrpc': '2.0', **value}), flush=True)


def result(frame, value):
    send({'id': frame['id'], 'result': value})


def error(frame, code, message, data=None):
    send({'id': frame['id'], 'error': {'code': code, 'message': message, 'data': data}})


def update(sid, kind, **values):
    send({'method': 'session/update', 'params': {
        'sessionId': sid, 'update': {'sessionUpdate': kind, **values}}})


def options(sid):
    selected = sessions[sid]
    result = [{'id': key, 'type': 'select', 'currentValue': selected[key],
             'options': [{'value': val, 'name': val} for val in values]}
            for key, values in [('model', ['gemini-4-neon', 'gemini-4-carbon']),
                                ('thought_level', ['low', 'high'])]]
    if selected['model'] == 'gemini-4-carbon' and (root / 'carbon-low-only').exists():
        result[1]['options'] = [{'value': 'low', 'name': 'Low'}]
    if selected['model'] == 'gemini-4-carbon' and (root / 'carbon-no-thought').exists():
        result = result[:1]
    return result


def save():
    path.write_text(json.dumps(sessions))


def public(sid, text):
    update(sid, 'agent_message_chunk', content={'type': 'text', 'text': text})


def complete(frame, sid, prompt):
    time.sleep(0.05)
    update(sid, 'agent_thought_chunk', content={'type': 'text', 'text': 'thought text'})
    if prompt == 'long-text':
        public(sid, 'x' * (2 * 1024 * 1024 + 1))
    else:
        public(sid, 'process text')
        update(sid, 'tool_call', toolCallId='tool-' + sid, title='Read', status='in_progress', rawInput={'path': 'file'})
        update(sid, 'tool_call_update', toolCallId='tool-' + sid, title='Read', status='completed', rawOutput='SECRET TOOL OUTPUT')
        if prompt == 'burst':
            for _ in range(600):
                public(sid, 'a')
        elif prompt != 'empty':
            public(sid, 'final ')
            public(sid, prompt)
        if prompt == 'model-update':
            sessions[sid]['model'] = 'gemini-4-carbon'
            sessions[sid]['thought_level'] = 'low'
            save()
            update(sid, 'config_option_update', configOptions=options(sid))
    result(frame, {'stopReason': 'future_reason' if prompt == 'future-stop' else 'end_turn'})


for line in sys.stdin:
    frame = json.loads(line)
    with (root / 'requests').open('a') as f:
        f.write(json.dumps(frame) + '\n')
    method = frame.get('method')
    params = frame.get('params', {})
    sid = params.get('sessionId')
    if method == 'initialize':
        result(frame, {'protocolVersion': 1, 'agentInfo': {'name': 'Antigravity ACP Server', 'version': '1.5.21'},
                       'agentCapabilities': {'sessionCapabilities': {'list': {}, 'resume': {}, 'close': {}}}})
    elif method == 'session/new':
        if (root / 'new-external').exists():
            error(frame, -32603, 'HTTP 503 overloaded SECRET')
            continue
        sid = next(iter(sessions)) if (root / 'duplicate-new').exists() and sessions else str(uuid.uuid4())
        sessions[sid] = {'model': 'gemini-4-neon', 'thought_level': 'high', 'cwd': params['cwd']}
        save()
        if (root / 'delay-new').exists():
            time.sleep(0.25)
        result(frame, {'sessionId': sid, 'configOptions': options(sid)})
    elif method == 'session/list':
        # Empty sessions are intentionally absent from native listings.
        result(frame, {'sessions': []})
    elif method == 'session/resume':
        if (root / 'resume-auth').exists():
            error(frame, -32000, 'authentication required SECRET')
            continue
        if sid not in sessions:
            error(frame, -32603, 'Failed to read session ' + sid + '; retry, or load it with session/load')
        else:
            result(frame, {'sessionId': sid, 'configOptions': options(sid)})
    elif method == 'session/set_mode':
        result(frame, {})
    elif method == 'session/set_config_option':
        key, value = params['configId'], params['value']
        valid = next(x for x in options(sid) if x['id'] == key)['options']
        if value not in [v['value'] for v in valid]:
            error(frame, -32602, 'Invalid configuration')
        else:
            sessions[sid][key] = value
            if key == 'model' and value == 'gemini-4-carbon' and ((root / 'carbon-low-only').exists() or (root / 'carbon-no-thought').exists()):
                sessions[sid]['thought_level'] = 'low'
            save()
            result(frame, {'configOptions': options(sid)})
    elif method == 'session/close':
        if (root / 'ignore-close').exists():
            continue
        # Model setters alone do not reliably survive a native close; Bridge must reapply them.
        if sid in sessions:
            sessions[sid]['model'] = 'gemini-4-neon'
            sessions[sid]['thought_level'] = 'high'
            save()
        result(frame, {})
    elif method == 'session/prompt':
        prompt = params['prompt'][0]['text']
        (root / ('prompt-' + sid)).write_text(prompt)
        if prompt.startswith('wait'):
            pending[sid] = frame
            (root / ('waiting-' + sid)).touch()
        elif prompt == 'permission':
            pid = 'permission-' + sid
            permissions[pid] = (frame, sid)
            send({'id': pid, 'method': 'session/request_permission', 'params': {
                'sessionId': sid, 'options': [{'kind': 'reject_once', 'optionId': 'deny-this-call'},
                                             {'kind': 'allow_once', 'optionId': 'allow-this-call'}]}})
        elif prompt == 'external':
            error(frame, -32603, 'HTTP 503 overloaded SECRET')
        elif prompt == 'uncertain':
            error(frame, -32603, 'SECRET upstream body', {'reason': 'stop_unconfirmed'})
        else:
            threading.Thread(target=complete, args=(frame, sid, prompt), daemon=True).start()
    elif method == 'session/cancel':
        (root / ('cancel-' + sid)).touch()
        if not (root / 'ignore-cancel').exists() and sid in pending:
            result(pending.pop(sid), {'stopReason': 'cancelled'})
    elif method is None and frame.get('id') in permissions:
        req, sid = permissions.pop(frame['id'])
        selected = frame.get('result', {}).get('outcome', {}).get('optionId', 'denied')
        public(sid, selected)
        result(req, {'stopReason': 'end_turn'})
    else:
        error(frame, -32601, 'Unsupported method')
