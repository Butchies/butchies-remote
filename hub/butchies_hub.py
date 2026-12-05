#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Butchies Hub – kleine Zentrale für das NAS (nur Python-Standardbibliothek, Python 3.9 reicht).

Die Programme (Video Converter, Encode Studio, KI Studio) melden hier alle paar Sekunden ihren Stand;
die Handy-App fragt nur den Hub. Befehle der App (Pausieren, Abbrechen, Schlafen legen) holt sich das
Programm bei seiner nächsten Meldung ab. Aufwecken schickt der Hub per Weck-Paket (Wake-on-LAN).

Start:     python3 butchies_hub.py
Benutzer:  python3 butchies_hub.py --adduser NAME        (fragt nach dem Passwort, mind. 8 Zeichen)
Schlüssel: python3 butchies_hub.py --show-key            (den tragen die Programme als „Hub-Schlüssel“ ein)
Handys:    python3 butchies_hub.py --devices | --approve ID
2-Schritt: python3 butchies_hub.py --totp NAME           (Geheimnis für Authenticator-App)
Umgebung:  HUB_PORT (8099), HUB_DATA (Datenordner), HUB_BIND (0.0.0.0)
"""
import base64
import getpass
import hashlib
import hmac
import json
import os
import secrets
import socket
import struct
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

VERSION = '0.2.0'
HERE = os.path.dirname(os.path.abspath(__file__))
DATA = os.environ.get('HUB_DATA', os.path.join(HERE, 'hub-data'))
PORT = int(os.environ.get('HUB_PORT', '8099'))
BIND = os.environ.get('HUB_BIND', '0.0.0.0')
CONF = os.path.join(DATA, 'hub.json')
LOCK = threading.RLock()
LIVE = {}                  # Programm-ID -> {'t': letzte Meldung, 'status': {...}, 'cmds': [...]}
FAILS = {}                 # IP -> [Zeitpunkte falscher Anmeldungen]
ONLINE_S = 12              # so lange gilt ein Programm nach der letzten Meldung als online
SESSION_DAYS = 30
ALLOWED = {                # welche Befehle die App je Programmart schicken darf
    'vc': {'pause', 'resume', 'cancel', 'clear'},
    'es': {'cancel', 'clear'},
    'ki': {'sleep'},
}


def now():
    return time.time()


def load():
    with LOCK:
        try:
            with open(CONF, encoding='utf-8') as f:
                c = json.load(f)
        except (OSError, ValueError):
            c = {}
        c.setdefault('key', secrets.token_urlsafe(18))
        c.setdefault('users', {})
        c.setdefault('devices', {})
        c.setdefault('programs', {})
        c.setdefault('sessions', {})
        c.setdefault('device_approval', True)
        return c


def save(c):
    with LOCK:
        os.makedirs(DATA, exist_ok=True)
        tmp = CONF + '.tmp'
        with open(tmp, 'w', encoding='utf-8') as f:
            json.dump(c, f, ensure_ascii=False, indent=1)
        os.replace(tmp, CONF)
        try:
            os.chmod(CONF, 0o600)
        except OSError:
            pass


def pw_hash(password, salt=None):
    salt = salt or secrets.token_hex(16)
    h = hashlib.pbkdf2_hmac('sha256', password.encode('utf-8'), bytes.fromhex(salt), 200_000)
    return {'salt': salt, 'hash': h.hex()}


def pw_check(password, rec):
    h = hashlib.pbkdf2_hmac('sha256', password.encode('utf-8'), bytes.fromhex(rec['salt']), 200_000)
    return hmac.compare_digest(h.hex(), rec['hash'])


def totp(secret_b32, t=None):
    key = base64.b32decode(secret_b32.upper() + '=' * (-len(secret_b32) % 8))
    n = int((t or now()) // 30)
    d = hmac.new(key, struct.pack('>Q', n), 'sha1').digest()
    o = d[-1] & 15
    return '%06d' % ((struct.unpack('>I', d[o:o + 4])[0] & 0x7fffffff) % 1000000)


def totp_ok(secret, code):
    code = str(code or '').strip()
    return any(hmac.compare_digest(totp(secret, now() + s * 30), code) for s in (-1, 0, 1))


def wake(mac):
    mac = mac.replace(':', '').replace('-', '')
    if len(mac) != 12:
        raise ValueError('Ungültige MAC-Adresse')
    pkt = b'\xff' * 6 + bytes.fromhex(mac) * 16
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    try:
        for port in (9, 7):
            s.sendto(pkt, ('255.255.255.255', port))
    finally:
        s.close()


def overview(c):
    out, pending = [], []
    for pid, p in c['programs'].items():
        live = LIVE.get(pid) or {}
        age = now() - live['t'] if live.get('t') else None
        row = {'id': pid, 'name': p.get('name', pid), 'kind': p.get('kind', ''), 'version': p.get('version', ''),
               'mac': bool(p.get('mac')), 'online': age is not None and age < ONLINE_S,
               'last': int(p.get('seen', 0)), 'status': live.get('status') or p.get('last_status') or {}}
        (out if p.get('approved') else pending).append(row)
    return {'programs': out, 'pending': pending}


class Handler(BaseHTTPRequestHandler):
    server_version = 'ButchiesHub/' + VERSION

    def log_message(self, *a):
        pass

    def cors(self):
        self.send_header('Access-Control-Allow-Origin', '*')
        self.send_header('Access-Control-Allow-Headers', 'Authorization, Content-Type')
        self.send_header('Access-Control-Allow-Methods', 'GET, POST, OPTIONS')

    def send(self, code, obj):
        data = json.dumps(obj, ensure_ascii=False).encode('utf-8')
        self.send_response(code)
        self.send_header('Content-Type', 'application/json; charset=utf-8')
        self.send_header('Content-Length', str(len(data)))
        self.send_header('Cache-Control', 'no-store')
        self.cors()
        self.end_headers()
        self.wfile.write(data)

    def body(self):
        n = int(self.headers.get('Content-Length') or 0)
        if n > 200_000:
            raise ValueError('zu groß')
        return json.loads(self.rfile.read(n) or b'{}')

    def user(self, c):
        tok = (self.headers.get('Authorization') or '').replace('Bearer ', '').strip()
        if not tok:
            return None
        s = c['sessions'].get(hashlib.sha256(tok.encode()).hexdigest())
        if s and s['exp'] > now() and s['user'] in c['users']:
            return s
        return None

    def do_OPTIONS(self):
        self.send_response(204)
        self.cors()
        self.end_headers()

    def do_GET(self):
        try:
            if self.path == '/api/ping':
                return self.send(200, {'ok': True, 'name': 'Butchies Hub', 'version': VERSION})
            c = load()
            if self.path == '/api/overview':
                if not self.user(c):
                    return self.send(401, {'error': 'login'})
                return self.send(200, dict(overview(c), ok=True, version=VERSION))
            return self.send(404, {'error': 'unbekannt'})
        except Exception as e:  # noqa: BLE001
            return self.send(500, {'error': str(e)})

    def do_POST(self):
        try:
            d = self.body()
            c = load()
            p = self.path
            ip = self.client_address[0]
            if p == '/api/agent/report':
                return self.agent_report(c, d)
            if p == '/api/login':
                return self.login(c, d, ip)
            s = self.user(c)
            if not s:
                return self.send(401, {'error': 'login'})
            if p == '/api/logout':
                for k, v in list(c['sessions'].items()):
                    if v is s:
                        del c['sessions'][k]
                save(c)
                return self.send(200, {'ok': True})
            if p == '/api/approve':
                pr = c['programs'].get(d.get('id'))
                if not pr:
                    return self.send(404, {'error': 'Programm unbekannt'})
                pr['approved'] = bool(d.get('on', True))
                save(c)
                return self.send(200, {'ok': True})
            if p == '/api/cmd':
                pr = c['programs'].get(d.get('id'))
                cmd = str(d.get('cmd', ''))
                if not pr or not pr.get('approved'):
                    return self.send(404, {'error': 'Programm unbekannt'})
                if cmd not in ALLOWED.get(pr.get('kind'), ()):
                    return self.send(400, {'error': 'Befehl nicht erlaubt'})
                with LOCK:
                    live = LIVE.setdefault(d['id'], {'t': 0, 'status': {}, 'cmds': []})
                    live['cmds'].append({'cmd': cmd, 'args': d.get('args') or {}})
                return self.send(200, {'ok': True})
            if p == '/api/wake':
                pr = c['programs'].get(d.get('id'))
                if not pr or not pr.get('approved') or not pr.get('mac'):
                    return self.send(400, {'error': 'Keine MAC-Adresse bekannt – das Programm muss einmal gemeldet haben.'})
                wake(pr['mac'])
                return self.send(200, {'ok': True})
            return self.send(404, {'error': 'unbekannt'})
        except ValueError as e:
            return self.send(400, {'error': str(e)})
        except Exception as e:  # noqa: BLE001
            return self.send(500, {'error': 'Interner Fehler: %s' % e})

    def agent_report(self, c, d):
        if not hmac.compare_digest(str(d.get('key', '')), c['key']):
            return self.send(403, {'error': 'Hub-Schlüssel falsch'})
        pid = str(d.get('id', ''))[:40]
        kind = d.get('kind') if d.get('kind') in ALLOWED else ''
        if not pid or not kind:
            return self.send(400, {'error': 'id/kind fehlt'})
        new = pid not in c['programs']
        pr = c['programs'].setdefault(pid, {'approved': False})
        if kind == 'ki':
            pr['ip'] = self.client_address[0]
        pr.update(name=str(d.get('name', pid))[:60], kind=kind, version=str(d.get('version', ''))[:20], seen=int(now()))
        if d.get('mac'):
            pr['mac'] = str(d['mac'])[:17]
        st = d.get('status') if isinstance(d.get('status'), dict) else {}
        with LOCK:
            live = LIVE.setdefault(pid, {'t': 0, 'status': {}, 'cmds': []})
            live['t'], live['status'] = now(), st
            cmds, live['cmds'] = live['cmds'], []
        pr['last_status'] = {k: st[k] for k in ('state', 'title', 'pct') if k in st}
        if new or int(now()) % 60 < 3:
            save(c)
        return self.send(200, {'ok': True, 'approved': bool(pr.get('approved')), 'commands': cmds if pr.get('approved') else []})

    def login(self, c, d, ip):
        fails = [t for t in FAILS.get(ip, []) if now() - t < 300]
        if len(fails) >= 5:
            return self.send(429, {'error': 'Zu viele Versuche – bitte 5 Minuten warten.'})
        name, rec = str(d.get('user', '')).strip(), None
        rec = c['users'].get(name)
        ok = bool(rec) and pw_check(str(d.get('password', '')), rec)
        if ok and rec.get('totp') and not totp_ok(rec['totp'], d.get('code')):
            if not d.get('code'):
                return self.send(401, {'error': 'code'})
            ok = False
        if not ok:
            FAILS[ip] = fails + [now()]
            return self.send(401, {'error': 'Name oder Passwort falsch'})
        dev = str(d.get('device', ''))[:64]
        if not dev:
            return self.send(400, {'error': 'Geräte-ID fehlt'})
        dv = c['devices'].setdefault(dev, {'name': str(d.get('devname', 'Handy'))[:40], 'approved': not c['device_approval'], 'first': int(now())})
        dv['seen'] = int(now())
        if not dv['approved']:
            save(c)
            return self.send(403, {'error': 'device_pending',
                                   'message': 'Dieses Handy muss am NAS freigegeben werden: python3 butchies_hub.py --approve %s' % dev[:8]})
        tok = secrets.token_urlsafe(32)
        c['sessions'][hashlib.sha256(tok.encode()).hexdigest()] = {'user': name, 'dev': dev, 'exp': now() + SESSION_DAYS * 86400}
        c['sessions'] = {k: v for k, v in c['sessions'].items() if v['exp'] > now()}
        save(c)
        return self.send(200, {'ok': True, 'token': tok, 'user': name})


def cli(argv):
    c = load()
    a = argv[0]
    if a == '--show-key':
        save(c)
        print(c['key'])
    elif a == '--adduser':
        name = argv[1]
        pw = getpass.getpass('Passwort (mind. 8 Zeichen): ')
        if len(pw) < 8 or pw != getpass.getpass('Nochmal: '):
            sys.exit('Zu kurz oder nicht gleich.')
        c['users'][name] = pw_hash(pw)
        save(c)
        print('Benutzer %s angelegt.' % name)
    elif a == '--totp':
        name = argv[1]
        if name not in c['users']:
            sys.exit('Benutzer unbekannt.')
        sec = base64.b32encode(secrets.token_bytes(10)).decode()
        c['users'][name]['totp'] = sec
        save(c)
        print('Geheimnis für die Authenticator-App: %s' % sec)
        print('(otpauth://totp/ButchiesHub:%s?secret=%s&issuer=ButchiesHub)' % (name, sec))
    elif a == '--devices':
        for k, v in c['devices'].items():
            print(k[:8], 'freigegeben' if v['approved'] else 'WARTET', v['name'])
    elif a == '--approve':
        hit = [k for k in c['devices'] if k.startswith(argv[1])]
        if len(hit) != 1:
            sys.exit('Handy nicht eindeutig gefunden (--devices zeigt die Liste).')
        c['devices'][hit[0]]['approved'] = True
        save(c)
        print('Freigegeben.')
    elif a == '--no-device-approval':
        c['device_approval'] = False
        save(c)
        print('Handys brauchen keine Freigabe mehr.')
    else:
        sys.exit(__doc__)


# ---------- KI-Durchgang: Handy -> Hub (Port KI_PORT) -> Mini-PC -----------
KI_PORT = int(os.environ.get('HUB_KI_PORT', '8098'))
KI_TARGET = os.environ.get('HUB_KI_TARGET', '')  # optional: ip:port, sonst IP der KI-Meldung + Port 80
HOP = {'connection', 'keep-alive', 'proxy-authenticate', 'proxy-authorization', 'te', 'trailers',
       'transfer-encoding', 'upgrade', 'host', 'content-length'}


def ki_target():
    if KI_TARGET:
        h, _, p = KI_TARGET.partition(':')
        return h, int(p or 80)
    for pr in load()['programs'].values():
        if pr.get('kind') == 'ki' and pr.get('approved') and pr.get('ip'):
            return pr['ip'], 80
    return None


class KiProxy(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    server_version = 'ButchiesHub-KI/' + VERSION

    def log_message(self, *a):
        pass

    def _tok_ok(self, c, tok):
        s = c['sessions'].get(hashlib.sha256(tok.encode()).hexdigest()) if tok else None
        return bool(s and s['exp'] > now() and s['user'] in c['users'])

    def _msg(self, code, text):
        b = text.encode('utf-8')
        self.send_response(code)
        self.send_header('Content-Type', 'text/plain; charset=utf-8')
        self.send_header('Content-Length', str(len(b)))
        self.send_header('Connection', 'close')
        self.end_headers()
        self.wfile.write(b)

    def handle_any(self):
        import http.client
        from urllib.parse import urlsplit, parse_qs, urlencode
        c = load()
        u = urlsplit(self.path)
        q = parse_qs(u.query)
        cookies = {}
        for part in (self.headers.get('Cookie') or '').split(';'):
            k, _, v = part.strip().partition('=')
            cookies[k] = v
        if 't' in q:  # erster Aufruf aus der App: Token -> Cookie
            if not self._tok_ok(c, q['t'][0]):
                return self._msg(401, 'Bitte in der App neu anmelden.')
            rest = {k: v for k, v in q.items() if k != 't'}
            self.send_response(302)
            self.send_header('Set-Cookie', 'hubk=%s; Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000' % q['t'][0])
            self.send_header('Location', u.path + ('?' + urlencode(rest, doseq=True) if rest else ''))
            self.send_header('Content-Length', '0')
            self.end_headers()
            return
        if not self._tok_ok(c, cookies.get('hubk', '')):
            return self._msg(401, 'Nicht angemeldet. Bitte die KI in der Butchies-Remote-App öffnen.')
        tg = ki_target()
        if not tg:
            return self._msg(503, 'KI Studio ist nicht verbunden oder nicht freigegeben.')
        n = int(self.headers.get('Content-Length') or 0)
        body = self.rfile.read(n) if n else None
        hd = {k: v for k, v in self.headers.items() if k.lower() not in HOP}
        try:
            conn = http.client.HTTPConnection(tg[0], tg[1], timeout=300)
            conn.request(self.command, self.path, body=body, headers=hd)
            r = conn.getresponse()
        except OSError:
            return self._msg(502, 'Der Mini-PC antwortet nicht (schläft er? In der App „Aufwecken“ drücken).')
        self.send_response(r.status)
        for k, v in r.getheaders():
            if k.lower() not in HOP:
                self.send_header(k, v)
        self.send_header('Connection', 'close')
        self.end_headers()
        try:  # ohne Pufferung weiterreichen (Chat-Antworten kommen Stück für Stück)
            while True:
                b = r.read1(8192) if hasattr(r, 'read1') else r.read(8192)
                if not b:
                    break
                self.wfile.write(b)
                self.wfile.flush()
        except OSError:
            pass
        finally:
            conn.close()

    do_GET = do_POST = do_PUT = do_DELETE = do_PATCH = do_HEAD = handle_any


def main():
    if len(sys.argv) > 1:
        return cli(sys.argv[1:])
    c = load()
    save(c)
    srv = ThreadingHTTPServer((BIND, PORT), Handler)
    srv.daemon_threads = True
    ks = ThreadingHTTPServer((BIND, KI_PORT), KiProxy)
    ks.daemon_threads = True
    threading.Thread(target=ks.serve_forever, daemon=True).start()
    print('Butchies Hub %s läuft auf Port %d' % (VERSION, PORT), flush=True)
    if not c['users']:
        print('Noch kein Benutzer: python3 butchies_hub.py --adduser NAME', flush=True)
    srv.serve_forever()


if __name__ == '__main__':
    main()
