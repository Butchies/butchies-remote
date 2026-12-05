#!/usr/bin/env python3
"""Butchies Remote für Windows (Version steht in VERSION).

Ein Programm, zwei Aufgaben:
  1) Steuerung – Converter, Encode Studio und KI Studio vom PC aus bedienen (wie die Handy-App).
  2) Hub-Zentrale – den Hub (sonst auf dem NAS) auf diesem PC laufen lassen: Benutzer, Handys freigeben, Status.
Nur Python-Standardbibliothek. Oberfläche im Edge/Chrome-App-Fenster.
"""
import base64
import http.client
import json
import os
import secrets
import shutil
import subprocess
import sys
import threading
import time
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit

HERE = os.path.dirname(os.path.abspath(getattr(sys, '_MEIPASS', __file__)))
VERSION = open(os.path.join(HERE, 'VERSION')).read().strip() if os.path.exists(os.path.join(HERE, 'VERSION')) else '1.0.0'
APPDATA = os.path.join(os.environ.get('APPDATA') or os.path.expanduser('~/.config'), 'ButchiesRemote')
os.makedirs(APPDATA, exist_ok=True)
os.environ.setdefault('HUB_DATA', os.path.join(APPDATA, 'hub-data'))
sys.path.insert(0, os.path.join(HERE, 'hub'))
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)) + '/../hub')
import butchies_hub as H  # noqa: E402

PORT = int(os.environ.get('BRP_PORT', '18780'))
CFG = os.path.join(APPDATA, 'config.json')
HUBSRV = {'main': None, 'ki': None}
LAST = [time.time()]


def cfg():
    try:
        with open(CFG, encoding='utf-8') as f:
            return json.load(f)
    except (OSError, ValueError):
        return {}


def cfg_save(d):
    c = cfg(); c.update(d)
    with open(CFG, 'w', encoding='utf-8') as f:
        json.dump(c, f)
    return c


# ---------- Hub auf diesem PC ----------
def hub_start():
    if HUBSRV['main']:
        return
    s = ThreadingHTTPServer((H.BIND, H.PORT), H.Handler); s.daemon_threads = True
    k = ThreadingHTTPServer((H.BIND, H.KI_PORT), H.KiProxy); k.daemon_threads = True
    for x in (s, k):
        threading.Thread(target=x.serve_forever, daemon=True).start()
    HUBSRV['main'], HUBSRV['ki'] = s, k


def hub_stop():
    for n in ('main', 'ki'):
        if HUBSRV[n]:
            HUBSRV[n].shutdown(); HUBSRV[n].server_close(); HUBSRV[n] = None


def autostart(on=None):
    try:
        import winreg
        k = winreg.OpenKey(winreg.HKEY_CURRENT_USER, r'Software\Microsoft\Windows\CurrentVersion\Run', 0, winreg.KEY_ALL_ACCESS)
        if on is None:
            try:
                winreg.QueryValueEx(k, 'ButchiesRemote'); return True
            except OSError:
                return False
        if on:
            winreg.SetValueEx(k, 'ButchiesRemote', 0, winreg.REG_SZ, '"%s" --hub' % sys.executable)
        else:
            try:
                winreg.DeleteValue(k, 'ButchiesRemote')
            except OSError:
                pass
        return on
    except Exception:  # noqa: BLE001 – nicht unter Windows
        return False


def local_state():
    c = H.load()
    return {'running': bool(HUBSRV['main']), 'port': H.PORT, 'ki_port': H.KI_PORT, 'key': c['key'],
            'approval': c['device_approval'], 'autostart': autostart(),
            'users': [{'name': n, 'totp': bool(u.get('totp'))} for n, u in c['users'].items()],
            'devices': [{'id': k, 'name': v.get('name', ''), 'approved': v.get('approved', False)} for k, v in c['devices'].items()],
            'programs': H.overview(c)}


def local_act(act, d):
    c = H.load()
    if act == 'start': hub_start()
    elif act == 'stop': hub_stop()
    elif act == 'adduser':
        n, pw = str(d.get('name', '')).strip(), str(d.get('password', ''))
        if not n or len(pw) < 8: raise ValueError('Name fehlt oder Passwort kürzer als 8 Zeichen.')
        c['users'][n] = H.pw_hash(pw); H.save(c)
    elif act == 'deluser':
        c['users'].pop(d.get('name'), None)
        c['sessions'] = {k: v for k, v in c['sessions'].items() if v.get('user') != d.get('name')}; H.save(c)
    elif act == 'totp':
        n = d.get('name')
        if n not in c['users']: raise ValueError('Benutzer unbekannt')
        sec = base64.b32encode(secrets.token_bytes(10)).decode(); c['users'][n]['totp'] = sec; H.save(c)
        return {'secret': sec, 'uri': 'otpauth://totp/ButchiesHub:%s?secret=%s&issuer=ButchiesHub' % (n, sec)}
    elif act == 'approve':
        if d.get('id') in c['devices']: c['devices'][d['id']]['approved'] = bool(d.get('on', True)); H.save(c)
    elif act == 'approval':
        c['device_approval'] = bool(d.get('on')); H.save(c)
    elif act == 'autostart': autostart(bool(d.get('on')))
    return {}


# ---------- Lokaler Server für die Oberfläche ----------
class UI(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'

    def log_message(self, *a): pass

    def out(self, code, body, ctype='application/json; charset=utf-8'):
        b = body if isinstance(body, bytes) else json.dumps(body, ensure_ascii=False).encode('utf-8')
        self.send_response(code); self.send_header('Content-Type', ctype); self.send_header('Content-Length', str(len(b)))
        self.send_header('Cache-Control', 'no-store'); self.end_headers(); self.wfile.write(b)

    def read(self):
        n = int(self.headers.get('Content-Length') or 0)
        return self.rfile.read(n) if n else b''

    def proxy(self, host, port, path, extra, grab=False):
        body = self.read() or None
        hd = {'Content-Type': 'application/json'}; hd.update(extra)
        try:
            cn = http.client.HTTPConnection(host, port, timeout=600)
            cn.request(self.command, path, body=body, headers=hd); r = cn.getresponse()
        except OSError:
            return self.out(502, {'error': 'net', 'message': 'Nicht erreichbar.'})
        self.send_response(r.status)
        for k, v in r.getheaders():
            if k.lower() == 'set-cookie' and grab and v.startswith('bki='):
                cfg_save({'ki': v.split('=', 1)[1].split(';')[0]})   # Browser darf Set-Cookie nicht lesen
            if k.lower() == 'content-type': self.send_header(k, v)
        self.send_header('Connection', 'close'); self.end_headers()
        try:
            while True:
                b = r.read1(8192)
                if not b: break
                self.wfile.write(b); self.wfile.flush()
        except OSError: pass
        finally: cn.close()
        self.close_connection = True

    def handle_any(self):
        p = self.path.split('?')[0]; c = cfg()
        try:
            if p == '/' or p == '/index.html':
                return self.out(200, open(os.path.join(HERE, 'ui', 'index.html'), 'rb').read(), 'text/html; charset=utf-8')
            if p == '/x/ping':
                LAST[0] = time.time(); return self.out(200, {'ok': True, 'version': VERSION})
            if p == '/x/cfg':
                if self.command == 'POST': c = cfg_save(json.loads(self.read() or b'{}'))
                return self.out(200, dict(c, version=VERSION))
            if p.startswith('/x/lh/'):
                act = p[6:]
                if act == 'state': return self.out(200, local_state())
                d = json.loads(self.read() or b'{}')
                try: return self.out(200, dict(local_act(act, d), ok=True))
                except ValueError as e: return self.out(400, {'error': str(e)})
            hub = urlsplit(c.get('hub') or 'http://127.0.0.1:%d' % H.PORT)
            if p.startswith('/x/hub/'):
                ex = {'Authorization': 'Bearer ' + c['token']} if c.get('token') else {}
                return self.proxy(hub.hostname, hub.port or 80, '/' + p[7:], ex)
            if p.startswith('/x/ki/'):
                ck = 'hubk=%s' % c.get('token', '') + ('; bki=%s' % c['ki'] if c.get('ki') else '')
                return self.proxy(hub.hostname, H.KI_PORT, '/' + p[6:], {'Cookie': ck}, grab=p == '/x/ki/api/login')
            self.out(404, {'error': 'unbekannt'})
        except Exception as e:  # noqa: BLE001
            self.out(500, {'error': str(e)})

    do_GET = do_POST = handle_any


def find_browser():
    for n in ('msedge', 'chrome', 'google-chrome', 'chromium'):
        if shutil.which(n): return shutil.which(n)
    for p in (r'C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe', r'C:\Program Files\Microsoft\Edge\Application\msedge.exe',
              r'C:\Program Files\Google\Chrome\Application\chrome.exe', r'C:\Program Files (x86)\Google\Chrome\Application\chrome.exe'):
        if os.path.exists(p): return p
    return None


def main():
    only_hub = '--hub' in sys.argv
    srv = ThreadingHTTPServer(('127.0.0.1', PORT), UI); srv.daemon_threads = True
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    if cfg().get('hub_on') or only_hub: hub_start()
    if '--nowindow' in sys.argv:
        while True: time.sleep(3600)
    url = 'http://127.0.0.1:%d/' % PORT
    if not only_hub:
        b = find_browser()
        if b:
            subprocess.Popen([b, '--app=' + url, '--window-size=1000,720', '--user-data-dir=' + os.path.join(APPDATA, 'win')])
        else:
            webbrowser.open(url)
    # läuft weiter, solange der Hub an ist; sonst endet es, wenn das Fenster zu ist
    time.sleep(8)
    while True:
        time.sleep(3)
        if not HUBSRV['main'] and time.time() - LAST[0] > 15: break
        if only_hub and not HUBSRV['main']: break


if __name__ == '__main__':
    main()
