#!/usr/bin/env python3
"""ACP fixture with replay, shared sessions, native cancellation and connection loss."""
import json
import os
import pathlib
import sys
import threading
import time
import uuid

root = pathlib.Path.cwd().parent
state_path = root / 'acp-sessions.json'
sessions = json.loads(state_path.read_text()) if state_path.exists() else {}
loaded = {}
lock = threading.Lock()
cancelled = set()
permission_replies = {}
with (root / 'acp-pids').open('a') as f:
    f.write(str(os.getpid()) + '\n')


def send(frame):
    with lock:
        print(json.dumps(dict(jsonrpc='2.0', **frame)), flush=True)


def result(frame, value):
    send({'id': frame['id'], 'result': value})


def error(frame, code, uncertain=False):
    send({'id': frame['id'], 'error': {'code': code, 'message': 'SECRET external error',
          'data': {'reason': 'stop_unconfirmed' if uncertain else 'known'}}})


def update(sid, kind, **values):
    send({'method': 'session/update', 'params': {'sessionId': sid,
          'update': dict(sessionUpdate=kind, **values)}})


def text(sid, mid, value, thought=False):
    update(sid, 'agent_thought_chunk' if thought else 'agent_message_chunk',
           messageId=mid, content={'type': 'text', 'text': value})


def metadata(sid):
    return {'modes': {'currentModeId': 'bypass_permissions'},
            'configOptions': [
                {'id': 'model', 'type': 'select', 'currentValue': '9',
                 'options': [{'value': '9', 'name': 'Probe Model'}]},
                {'id': 'effort', 'type': 'select', 'currentValue': 'medium',
                 'options': [{'value': 'medium', 'name': 'Medium'}]},
            ], '_meta': {'cwd': loaded[sid]['cwd']}}


def persist():
    with lock:
        state_path.write_text(json.dumps(sessions))


def prompt(frame):
    sid = frame['params']['sessionId']
    query = frame['params']['prompt'][0]['text']
    if (root / 'hold-bootstrap').exists():
        (root / 'bootstrap-started').write_text('yes')
        query = 'hold'
    if query == 'delayed-hold':
        (root / ('admitting-' + sid)).write_text('yes')
        time.sleep(.4)
        cancelled.discard(sid)
    if sid not in loaded:
        error(frame, -32002)
        return
    sessions[sid] = loaded[sid]
    persist()
    text(sid, 'same', 'internal thought ' + query, thought=True)
    if query == 'uncertain':
        error(frame, -32603, True)
        return
    if query == 'transport-loss':
        sys.stdout.close()
        while not (root / 'finish-loss').exists():
            time.sleep(.01)
        os._exit(0)
    if query in ('hold', 'delayed-hold', 'ignore-stop'):
        (root / ('started-' + sid)).write_text('yes')
        while not (root / ('finish-' + sid)).exists():
            if sid in cancelled and query in ('hold', 'delayed-hold'):
                result(frame, {'stopReason': 'cancelled'})
                return
            time.sleep(.01)
    if query == 'permission':
        request_id = 'permission-' + sid
        send({'id': request_id, 'method': 'session/request_permission', 'params': {
            'sessionId': sid, 'options': [{'kind': 'allow_once', 'optionId': 'YES'},
                                        {'kind': 'reject_once', 'optionId': 'NO'}]}})
        while request_id not in permission_replies and sid not in cancelled:
            time.sleep(.01)
        if sid in cancelled:
            send({'method': '$/cancel_request', 'params': {'requestId': request_id}})
            result(frame, {'stopReason': 'cancelled'})
            return
    if query == 'tool-only':
        update(sid, 'tool_call', toolCallId='tool', title='Read', status='in_progress')
        update(sid, 'tool_call_update', toolCallId='tool', status='completed')
    else:
        update(sid, 'tool_call', toolCallId='tool', title='Read', status='in_progress')
        update(sid, 'tool_call_update', toolCallId='tool', status='completed')
        text(sid, 'same', 'final ' + query)
    result(frame, {'stopReason': 'end_turn'})


def receive(frame):
    with lock:
        with (root / 'acp-requests').open('a') as f:
            f.write(json.dumps(frame) + '\n')
    method = frame.get('method')
    p = frame.get('params', {})
    if not method:
        permission_replies[frame['id']] = frame.get('result')
    elif method == 'initialize':
        assert p['clientInfo']['name']
        result(frame, {'protocolVersion': 1, 'agentInfo': {'name': 'doubao'},
                      'agentCapabilities': {'loadSession': True, 'sessionCapabilities': {'list': {}}}})
    elif method == 'session/new':
        sid = str(uuid.uuid4())
        loaded[sid] = {'cwd': p['cwd']}
        result(frame, dict(sessionId=sid, **metadata(sid)))
    elif method == 'session/list':
        result(frame, {'sessions': [{'sessionId': sid, 'cwd': s['cwd']} for sid, s in sessions.items()
                                  if not p.get('cwd') or p['cwd'] == s['cwd']]})
    elif method == 'session/load':
        sid = p['sessionId']
        if sid in loaded:
            error(frame, -32901)
        elif sid not in sessions:
            error(frame, -32002)
        elif sessions[sid]['cwd'] != p['cwd']:
            error(frame, -32602)
        else:
            loaded[sid] = sessions[sid]
            text(sid, 'history', 'REPLAY MUST NOT LEAK')
            text(sid, 'history', 'REPLAY THOUGHT', thought=True)
            if (root / 'delay-load').exists():
                (root / 'loading').write_text('yes')
                while not (root / 'finish-load').exists():
                    time.sleep(.01)
            result(frame, metadata(sid))
    elif method == 'session/set_mode':
        assert p['modeId'] == 'bypass_permissions'
        result(frame, {})
    elif method == 'session/prompt':
        cancelled.discard(p['sessionId'])
        threading.Thread(target=prompt, args=(frame,), daemon=True).start()
    elif method == 'session/cancel':
        cancelled.add(p['sessionId'])
        (root / ('cancel-' + p['sessionId'])).write_text('yes')
    else:
        error(frame, -32601)


for line in sys.stdin:
    receive(json.loads(line))
