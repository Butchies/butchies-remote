# -*- coding: utf-8 -*-
"""Meldet den Stand eines Butchies-Programms an den Butchies Hub (NAS) und führt Befehle aus der Handy-App aus.

Gleiche Datei in allen drei Programmen. Tut nichts, solange kein Hub eingetragen und „an“ ist.
Konfiguration (JSON, z. B. remote.json): {"on": true, "hub": "http://192.168.178.20:8099", "key": "...", "id": "...", "name": "..."}
"""
import json
import os
import secrets
import socket
import threading
import time
import urllib.request


class RemoteAgent:
    def __init__(self, path, kind, label, version, status_fn, command_fn, mac_fn=None, every=2.0):
        self.path, self.kind, self.label, self.version = str(path), kind, label, version
        self.status_fn, self.command_fn, self.mac_fn, self.every = status_fn, command_fn, mac_fn, every
        self.info = {'state': 'aus', 'text': 'Nicht eingerichtet'}
        self.lock = threading.Lock()

    def conf(self):
        try:
            with open(self.path, encoding='utf-8') as f:
                c = json.load(f)
        except (OSError, ValueError):
            c = {}
        return c if isinstance(c, dict) else {}

    def save(self, **kw):
        with self.lock:
            c = self.conf()
            c.update(kw)
            if not c.get('id'):
                c['id'] = '%s-%s' % (self.kind, secrets.token_hex(4))
            if not c.get('name'):
                c['name'] = '%s (%s)' % (self.label, socket.gethostname())
            os.makedirs(os.path.dirname(self.path) or '.', exist_ok=True)
            tmp = self.path + '.tmp'
            with open(tmp, 'w', encoding='utf-8') as f:
                json.dump(c, f, ensure_ascii=False)
            os.replace(tmp, self.path)
            return c

    def public(self):
        c = self.conf()
        return {'on': bool(c.get('on')), 'hub': c.get('hub', ''), 'hasKey': bool(c.get('key')), 'name': c.get('name', ''), 'info': self.info}

    def report(self, c):
        body = {'key': c.get('key', ''), 'id': c.get('id'), 'kind': self.kind, 'name': c.get('name'), 'version': self.version,
                'status': self.status_fn(), 'mac': self.mac_fn() if self.mac_fn else ''}
        req = urllib.request.Request(c['hub'].rstrip('/') + '/api/agent/report', json.dumps(body).encode('utf-8'),
                                     {'Content-Type': 'application/json'})
        with urllib.request.urlopen(req, timeout=6) as r:
            return json.loads(r.read().decode('utf-8'))

    def once(self):
        """Eine Meldung; liefert (ok, Text). Führt erhaltene Befehle aus."""
        c = self.conf()
        if not c.get('hub') or not c.get('key'):
            self.info = {'state': 'aus', 'text': 'Nicht eingerichtet'}
            return False, self.info['text']
        if not c.get('id'):
            c = self.save()
        try:
            r = self.report(c)
        except Exception as e:  # noqa: BLE001
            msg = str(e)
            if hasattr(e, 'read'):
                try:
                    msg = json.loads(e.read().decode('utf-8')).get('error', msg)
                except Exception:  # noqa: BLE001
                    pass
            self.info = {'state': 'fehler', 'text': 'Hub nicht erreichbar: %s' % msg}
            return False, self.info['text']
        for cm in r.get('commands') or []:
            try:
                self.command_fn(cm.get('cmd'), cm.get('args') or {})
            except Exception:  # noqa: BLE001
                pass
        self.info = {'state': 'ok' if r.get('approved') else 'wartet',
                     'text': 'Verbunden' if r.get('approved') else 'Verbunden – in der Handy-App noch freigeben'}
        return True, self.info['text']

    def loop(self):
        while True:
            time.sleep(self.every)
            if self.conf().get('on'):
                try:
                    self.once()
                except Exception:  # noqa: BLE001
                    pass

    def start(self):
        threading.Thread(target=self.loop, daemon=True).start()
