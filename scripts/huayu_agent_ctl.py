"""Locked, shell-only HuayuAgent transport. Set HUAYUAGENT_DEBUG_TOKEN for --release."""
import argparse
import base64
import contextlib
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import sys
import tempfile
import time


class ControlError(Exception):
    pass


def home():
    return (Path(os.environ['LOCALAPPDATA']) if os.name == 'nt' else Path.home() / '.local/share') / 'HuayuAgent'


def adb(*args, data=None, timeout=5):
    if timeout <= 0:
        raise ControlError('TIMEOUT')
    try:
        result = subprocess.run(['adb', *args], input=data, capture_output=True, timeout=min(timeout, 5))
    except subprocess.TimeoutExpired:
        raise ControlError('ADB_TIMEOUT') from None
    except OSError:
        raise ControlError('ADB_START_FAILED') from None
    if result.returncode:
        raise ControlError('ADB_FAILED')
    return result.stdout


def serial_for(serial):
    args = ['-s', serial] if serial else []
    value = adb(*args, 'get-serialno').decode('utf8').strip()
    if not value or value == 'unknown':
        raise ControlError('DEVICE_OFFLINE')
    return value


def device_path(serial):
    return home() / 'locks' / hashlib.sha256(serial.encode()).hexdigest()


@contextlib.contextmanager
def exclusive(path):
    """Process death releases the kernel lock. Never unlink a live lock inode."""
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open('a+b') as file:
        file.seek(0)
        try:
            if os.name == 'nt':
                import msvcrt
                msvcrt.locking(file.fileno(), msvcrt.LK_NBLCK, 1)
            else:
                import fcntl
                fcntl.flock(file, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError as error:
            import errno
            if error.errno not in (errno.EACCES, errno.EAGAIN, errno.EDEADLK):
                raise
            raise ControlError('DEVICE_LOCKED') from None
        yield


def lock_status(path):
    try:
        with exclusive(path):
            return 'AVAILABLE'
    except ControlError as error:
        return str(error)


def unpack(output):
    fields = re.findall(rb'(?:\[\{|, )wire64=([A-Za-z0-9_=-]+)(?=, |\}\])', output)
    if len(fields) != 1:
        raise ControlError('INVALID_PROVIDER_REPLY')
    envelope = json.loads(base64.urlsafe_b64decode(fields[0]))
    body = json.loads(envelope['body'])
    if envelope['statusCode'] != 200:
        raise ControlError('RPC_%d' % envelope['statusCode'])
    return body


class Device:
    def __init__(self, serial, release=False):
        self.serial = serial
        self.package = 'com.huayu.agent' if release else 'com.huayu.agent.debug'
        self.token = os.environ['HUAYUAGENT_DEBUG_TOKEN'] if release else None
        if release and not re.fullmatch('[A-Za-z0-9_-]+', self.token):
            raise ControlError('INVALID_SESSION')
        self.deadline = float('inf')
        self.log_window = None

    def invoke(self, *args, data=None):
        return adb('-s', self.serial, *args, data=data, timeout=self.deadline - time.monotonic())

    def call(self, method, args):
        packed = base64.urlsafe_b64encode(json.dumps(args, allow_nan=False).encode())
        # Only static syntax and a quoted method go through the shell; no host argv secrets.
        command = ('read -r params && content call --uri content://' + self.package + '.debug-api'
                   ' --method ' + shlex.quote(method) + ' --extra "params64:s:$params"')
        data = packed + b'\n'
        if self.token:
            command = 'read -r token && ' + command + ' --extra "X-HuayuAgent-Debug-Token:s:$token"'
            data = self.token.encode() + b'\n' + data
        return unpack(self.invoke('shell', '-T', command, data=data))

    def probe(self):
        info = self.call('system.capabilities', {})
        if info['protocol'] != 'HuayuAgent/1' or info['packageName'] != self.package:
            raise ControlError('APP_MISMATCH')
        if 'HUAYUAGENT_VERSION' in os.environ and info['versionName'] != os.environ['HUAYUAGENT_VERSION']:
            raise ControlError('VERSION_MISMATCH')
        if 'HUAYUAGENT_SIGNER_SHA256' in os.environ and os.environ['HUAYUAGENT_SIGNER_SHA256'].lower() not in info['signers']:
            raise ControlError('SIGNER_MISMATCH')
        if self.log_window is None:
            self.log_window = int(info['pid']), int(info['deviceTimeMs'])
        return self.call('system.state', {})

    def diagnostics(self):
        pid, start = self.log_window
        output = self.invoke('shell', 'logcat', '-d', '-v', 'epoch', '--pid', str(pid),
                             '-T', f'{start // 1000}.{start % 1000:03d}')
        for line in output.splitlines():
            # Keep only the device timestamp and priority. Hash tags and messages too.
            match = re.match(rb'\s*(\d+\.\d+)\s+\d+\s+\d+\s+([VDIWEF])\s+', line)
            if match:
                yield f'{match[1].decode()} {match[2].decode()} {hashlib.sha256(line).hexdigest()}'

    def screenshot(self, path):
        png = self.invoke('exec-out', 'screencap', '-p')
        if not png.startswith(b'\x89PNG\r\n\x1a\n'):
            raise ControlError('SCREENSHOT_FAILED')
        path.parent.mkdir(exist_ok=True)
        path.write_bytes(png)


def redact(value):
    # Opaque digest covers arbitrary extension keys as well as values.
    return {'sha256': hashlib.sha256(json.dumps(value, sort_keys=True).encode()).hexdigest()}


def self_test():
    with tempfile.TemporaryDirectory() as directory:
        path = Path(directory) / 'lock'
        with exclusive(path):
            test = 'from huayu_agent_ctl import *; print(lock_status(Path(sys.argv[1])))'
            assert subprocess.check_output([sys.executable, '-B', '-c', test, str(path)],
                                           cwd=Path(__file__).parent, timeout=5).strip() == b'DEVICE_LOCKED'
        assert lock_status(path) == 'AVAILABLE'
    wire = base64.urlsafe_b64encode(json.dumps({'statusCode': 200, 'body': '{"x":"a, b"}'}).encode())
    assert unpack(b'Result: Bundle[{ok=true, wire64=' + wire + b'}]') == {'x': 'a, b'}
    assert 'private' not in str(redact({'private': 'private'}))
    print('PASS')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--self-test', action='store_true')
    parser.add_argument('action', nargs='?', choices=['lock-status', 'call'])
    parser.add_argument('method', nargs='?')
    parser.add_argument('--args', default='{}', help='JSON object or - for stdin')
    parser.add_argument('--serial')
    parser.add_argument('--release', action='store_true')
    parser.add_argument('--redact', action=argparse.BooleanOptionalAction, default=True)
    opts = parser.parse_args()
    if opts.self_test:
        return self_test()
    if not opts.action or (opts.action == 'call' and not opts.method):
        parser.error('expected lock-status or call METHOD')
    serial = serial_for(opts.serial)
    path = device_path(serial)
    if opts.action == 'lock-status':
        print(lock_status(path))
        return
    args = json.loads(sys.stdin.read() if opts.args == '-' else opts.args)
    if not isinstance(args, dict):
        parser.error('expected JSON object')
    with exclusive(path):
        value = Device(serial, opts.release).call(opts.method, args)
        print(json.dumps(redact(value) if opts.redact else value, ensure_ascii=False))


if __name__ == '__main__':
    try:
        main()
    except (ControlError, OSError, ValueError, KeyError, TypeError) as error:
        sys.exit(str(error) if isinstance(error, ControlError) else type(error).__name__)
