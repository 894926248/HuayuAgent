#!/usr/bin/env python3
"""Huayu Linux bridge. Set HUAYU_BRIDGE_TOKEN or supply a private --token-file.
Remote listeners require --cert and --key (a trusted HTTPS certificate chain).
Sign into a CLI on Linux with HOME=$HOME/.huayu-bridge/homes/agy/default
and the absolute path to the installed binary, e.g. $HOME/.local/bin/agy.
Only pair trusted devices: agent CLIs are not an OS sandbox. Run as a dedicated user.
"""
import argparse
import hmac
import http.client
import json
import os
from pathlib import Path
import platform
import re
import secrets
import selectors
import signal
import tempfile
import time
import ssl
import subprocess
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.request import build_opener, HTTPRedirectHandler

ROOT = Path.home()
INSTALLERS = {
    'agy': ('https://antigravity.google/cli', ROOT / '.local/bin/agy'),
    'claude': ('https://claude.ai/install.sh', ROOT / '.local/bin/claude'),
    'opencode': ('https://opencode.ai/install', ROOT / '.opencode/bin/opencode'),
}
OPERATIONS = ('install', 'version', 'uninstall', 'run')
LIMIT = 32768
SECRET = re.compile(r'(?i)(?:bearer\s+|(?:api[_-]?key|password|secret|token)["\s:=]+)[^\s",]+|(?:sk-|AIza)[\w-]{12,}')


class SecureRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if not newurl.startswith('https://'):
            raise OSError('Insecure redirect')
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def execute(argv, home, timeout, token):
    # No inherited bridge credentials, API keys, shell startup hooks or shared XDG paths.
    env = {'HOME': str(home), 'PATH': '/usr/local/bin:/usr/bin:/bin', 'LANG': 'C.UTF-8', 'TERM': 'dumb'}
    with subprocess.Popen(argv, cwd=home, env=env, shell=False, start_new_session=True,
                          stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE) as proc:
        buffers = [bytearray(), bytearray()]

        deadline = time.monotonic() + timeout
        # Drain both streams even after reaching the retained byte limit. A child
        # inheriting a pipe must not extend the request beyond its deadline.
        with selectors.DefaultSelector() as poll:
            for pipe, buf in zip((proc.stdout, proc.stderr), buffers):
                poll.register(pipe, selectors.EVENT_READ, buf)
            while poll.get_map() and time.monotonic() < deadline:
                for key, _ in poll.select(max(0, deadline - time.monotonic())):
                    chunk = os.read(key.fd, 8192)
                    if not chunk:
                        poll.unregister(key.fd)
                    else:
                        key.data.extend(chunk[:max(0, LIMIT + len(token) - len(key.data))])
        try:
            code = proc.wait(timeout=max(0, deadline - time.monotonic()))
        except subprocess.TimeoutExpired:
            try:
                os.killpg(proc.pid, signal.SIGKILL)
            except ProcessLookupError:
                if proc.poll() is None:
                    raise
            proc.wait()
            code = 124
        if code < 0:
            code = 128 - code
        out, err = [SECRET.sub('[redacted]', b.decode('utf-8', 'replace').replace(token, '[redacted]'))[:LIMIT]
                    for b in buffers]
        return dict(ok=code == 0, exitCode=code, stdout=out, stderr=err)


def version(cli, token):
    binary = INSTALLERS[cli][1]
    if not binary.is_file():
        return dict(ok=False, exitCode=127, version=None)
    result = execute([str(binary), '--version'], ROOT, 5, token)
    text = (result['stdout'].strip() or result['stderr'].strip()).splitlines()
    if result['ok'] and not text:
        return dict(ok=False, exitCode=1, version=None)
    return dict(ok=result['ok'], exitCode=result['exitCode'], version=text[0][:160] if result['ok'] else None)


def operate(op, data, token):
    if not isinstance(data, dict) or not isinstance(data.get('cliId'), str) or data['cliId'] not in INSTALLERS:
        raise ValueError('cliId')
    cli = data['cliId']
    url, binary = INSTALLERS[cli]
    allowed = {'cliId', 'prompt', 'model', 'accountId', 'timeoutMs'} if op == 'run' else {'cliId'}
    if data.keys() - allowed:
        raise ValueError('fields')
    if op == 'version':
        return version(cli, token)
    if op == 'uninstall':
        binary.unlink(missing_ok=True)  # Never follow the link into a version or account directory.
        return dict(ok=True, exitCode=0)
    if op == 'install':
        with build_opener(SecureRedirect()).open(url, timeout=30) as response:
            script = response.read(1048577)
            if len(script) > 1048576 or not script.startswith(b'#!'):
                raise OSError('Invalid installer')
        # Only the fixed official installer is interpreted; no request values enter the script.
        with tempfile.NamedTemporaryFile() as f:
            f.write(script)
            f.flush()
            result = execute(['/bin/bash', f.name], ROOT, 300, token)
        if result['ok']:
            result.update(version(cli, token))
        else:
            result['version'] = None
        return result
    account = data.get('accountId', 'default')
    prompt = data.get('prompt')
    model = data.get('model')
    timeout = data.get('timeoutMs', 120000)
    if (not isinstance(account, str) or not re.fullmatch(r'[A-Za-z0-9_-]{1,96}', account)
            or not isinstance(prompt, str) or not prompt.strip() or '\0' in prompt or len(prompt.encode()) > 120000
            or type(timeout) is not int or not 1 <= timeout <= 300000
            or (model is not None and (not isinstance(model, str) or not re.fullmatch(r'[\w][\w./:-]{0,127}', model)))):
        raise ValueError('arguments')
    home = ROOT / '.huayu-bridge' / 'homes' / cli / account
    home.mkdir(mode=0o700, parents=True, exist_ok=True)
    if home.resolve() != home:
        raise OSError('Linked home')
    home.chmod(0o700)
    if not binary.is_file():
        return dict(ok=False, exitCode=127, stdout='', stderr='CLI not installed')
    argv = [str(binary)]
    if cli == 'opencode':
        argv.append('run')
    if model:
        argv.extend(['--model', model])
    # Bind flag-like prompts to a value, never to additional command options.
    argv.extend(['--', prompt] if cli == 'opencode' else ['-p', ' ' + prompt if prompt.startswith('-') else prompt])
    return execute(argv, home, timeout / 1000, token)


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        # Request targets and headers are untrusted and may contain credentials.
        return

    def setup(self):
        super().setup()
        self.connection.settimeout(15)

    def reply(self, status, payload):
        body = json.dumps(payload, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header('Content-Type', 'application/json; charset=utf-8')
        self.send_header('Content-Length', str(len(body)))
        self.send_header('Cache-Control', 'no-store')
        self.end_headers()
        self.wfile.write(body)

    def parse_request(self):
        if not super().parse_request():
            return False
        auth = self.headers.get_all('Authorization', [])
        if len(auth) != 1 or not hmac.compare_digest(auth[0].encode(), b'Bearer ' + self.server.token.encode()):
            self.reply(401, {'ok': False})
            return False
        return True

    def do_GET(self):
        if self.path != '/v1/health':
            return self.reply(404, {'ok': False})
        try:
            clis = {}
            for cli in INSTALLERS:
                v = version(cli, self.server.token)
                clis[cli] = dict(installed=v['ok'], version=v['version'])
            self.reply(200, dict(ok=True, os=platform.system(), arch=platform.machine(), clis=clis))
        except OSError:
            self.reply(503, {'ok': False})

    def do_POST(self):
        if self.path not in ('/v1/cli/' + op for op in OPERATIONS):
            return self.reply(404, {'ok': False})
        try:
            size = int(self.headers.get('Content-Length', '0'))
            if not 0 < size <= 524288 or 'Transfer-Encoding' in self.headers:
                raise ValueError('size')
            data = json.loads(self.rfile.read(size).decode())
            result = operate(self.path.rsplit('/', 1)[1], data, self.server.token)
        except (ValueError, RecursionError):
            return self.reply(400, {'ok': False})
        except (OSError, http.client.HTTPException):
            # The bridge itself is reachable; distinguish a failed operation from
            # an unavailable runtime without returning local paths or secrets.
            return self.reply(200, dict(ok=False, exitCode=1, version=None, stdout='',
                                        stderr='Linux CLI operation failed'))
        self.reply(200, result)


def self_test():
    with ThreadingHTTPServer(('127.0.0.1', 0), Handler) as server:
        server.token = secrets.token_hex(32)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            for expected, path, body in [(401, 'health', None), (200, 'health', None),
                                         (400, 'cli/install', b'{"cliId":"unknown"}'),
                                         (400, 'cli/run', b'{"cliId":"agy","prompt":"test","accountId":".."}')]:
                conn = http.client.HTTPConnection(*server.server_address, timeout=20)
                headers = {} if expected == 401 else {'Authorization': 'Bearer ' + server.token}
                conn.request('POST' if body else 'GET', '/v1/' + path, body, headers)
                res = conn.getresponse()
                payload = json.load(res)
                conn.close()
                if res.status != expected or payload['ok'] != (expected == 200):
                    raise RuntimeError('Self-test failed: ' + path)
        finally:
            server.shutdown()
    print('Linux bridge self-test passed (401, 200, 400, 400)')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--host', default='127.0.0.1')
    parser.add_argument('--port', type=int, default=47821)
    parser.add_argument('--token-file', type=Path)
    parser.add_argument('--cert')
    parser.add_argument('--key')
    parser.add_argument('--self-test', action='store_true')
    args = parser.parse_args()
    os.umask(0o077)
    if args.self_test:
        # Do not launch or depend on any real user installation during diagnostics.
        with tempfile.TemporaryDirectory() as directory:
            for cli, (url, _) in INSTALLERS.items():
                INSTALLERS[cli] = (url, Path(directory) / cli)
            return self_test()
    token = args.token_file.read_text().rstrip('\r\n') if args.token_file else os.environ.pop('HUAYU_BRIDGE_TOKEN', '')
    if not re.fullmatch(r'[!-~]{32,512}', token):
        parser.error('A 32–512 character ASCII bearer token is required')
    if bool(args.cert) != bool(args.key) or (args.host not in ('localhost', '127.0.0.1') and not args.cert):
        parser.error('Remote endpoints require --cert and --key')
    host = '127.0.0.1' if args.host == 'localhost' else args.host
    with ThreadingHTTPServer((host, args.port), Handler) as server:
        server.token = token
        if args.cert:
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            context.load_cert_chain(args.cert, args.key)
            server.socket = context.wrap_socket(server.socket, server_side=True)
        server.serve_forever()


if __name__ == '__main__':
    main()
