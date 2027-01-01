"""HuayuAgent headless scenarios. Step indices are zero-based; --bindings - reads resume variables from stdin."""
import argparse
from datetime import datetime
import json
import operator
from pathlib import Path
import re
import shutil
import statistics
import sys
import tempfile
import time
import uuid

from huayu_agent_ctl import ControlError, Device, device_path, exclusive, home, redact, serial_for


def call(method, **args):
    return dict(op='call', method=method, args=args)


TAB = '${page.tabId}'
SCENES = {
    'preflight': [],  # Every run starts with system.capabilities and system.state.
    'chat_stream': [dict(call('chat.send', prompt='test', stream=True, mockProvider=True), saveAs='chat'),
                    call('run.status', runId='${chat.runId}'), call('run.cancel', runId='${chat.runId}')],
    'items_needs_you': [call('item.list'), dict(call('item.upsert', title='test', needsDecision=True), saveAs='item'),
                        call('decision.answer', decisionId='${item.decisionId}', answers=['test'])],
    'workers': [call('worker.list'), dict(call('worker.spawn', task='test'), saveAs='worker'),
                call('worker.cancel', workerId='${worker.workerId}', cascade=True)],
    'automations': [call('automation.list'), dict(call('automation.upsert', name='test', kind='NotifyModel',
                                                     mockProvider=True, enabled=False), saveAs='job'),
                    call('automation.trigger_once', automationId='${job.automationId}'),
                    call('automation.runs', automationId='${job.automationId}')],
    'hybrowser': [dict(call('browser.open', url='data:text/html,<article>test<input><button>test</button></article>'), saveAs='page'),
                  call('browser.tabs'), call('browser.snapshot', tabId=TAB),
                  call('browser.click', tabId=TAB, selector='input'),
                  call('browser.type', tabId=TAB, selector='input', text='test'),
                  call('browser.scroll', tabId=TAB, direction='down'),
                  call('browser.wait_for', tabId=TAB, selector='article'),
                  call('browser.screenshot', tabId=TAB), call('browser.extract_article', tabId=TAB)],
    'smoke': [call(method) for method in ('project.list', 'catalog.list', 'bot.templates.list', 'updater.status')],
}
COMPARE = dict(eq=operator.eq, ne=operator.ne, lt=operator.lt, lte=operator.le,
               gt=operator.gt, gte=operator.ge, contains=operator.contains)
PROBES = ('state', 'system_metrics', 'frame_metrics')
ERRORS = (ControlError, KeyError, IndexError, ValueError, TypeError, OSError)


def field(value, path):
    for key in path.split('.'):
        value = value[int(key)] if isinstance(value, list) else value[key]
    return value


def expand(value, variables):
    if isinstance(value, dict):
        return {k: expand(v, variables) for k, v in value.items()}
    if isinstance(value, list):
        return [expand(v, variables) for v in value]
    if isinstance(value, str):
        match = re.fullmatch(r'\$\{([^}]+)\}', value)
        if match:
            return field(variables, match[1])
        return re.sub(r'\$\{([^}]+)\}', lambda m: str(field(variables, m[1])), value)
    return value


def matches(value, step, path):
    key, = (k for k in (*COMPARE, 'exists') if k in step)
    try:
        actual = field(value, path)
    except (KeyError, IndexError):
        if key == 'exists':
            return step[key] is False
        raise
    return step[key] is True if key == 'exists' else COMPARE[key](actual, step[key])


def positive(value):
    if type(value) is not int or value <= 0:
        raise ValueError('expected positive integer')
    return value


def flatten(steps, times):
    for _ in range(positive(times)):
        for step in steps:
            if step['op'] == 'repeat':
                yield from flatten(step['steps'], step['times'])
            else:
                yield step


def validate_plan(steps, opts):
    """Resolve breakpoints before allowing any mutations, without materializing repeats."""
    def validate(items):
        if not isinstance(items, list):
            raise ValueError('expected steps')
        for step in items:
            op = step['op']
            if op == 'repeat':
                positive(step['times'])
                validate(step['steps'])
            elif op in ('call', 'wait'):
                if not isinstance(step['method'], str) or not step['method'] or not isinstance(step.get('args', {}), dict):
                    raise ValueError('invalid request')
                if op == 'wait':
                    positive(step['timeoutMs'])
                    if 'untilField' not in step and step.get('untilExpr') != 'all_terminal':
                        raise ValueError('invalid wait')
            elif op == 'assert':
                if not {'field', 'target'} <= step.keys() or len(step.keys() & {*COMPARE, 'exists'}) != 1:
                    raise ValueError('invalid assertion')
            elif op == 'sleep':
                positive(step['ms'])
            elif op not in ('probe', 'backup', 'restore_verify', 'breakpoint', 'frame_metrics',
                             'system_metrics', 'reset_frame_metrics'):
                raise ControlError('INVALID_OP')
    validate(steps)
    positive(opts.repeat)
    selectors = [v for v in (opts.start_at, opts.stop_at) if v is not None]
    if selectors:
        for i, step in enumerate(flatten(steps, opts.repeat)):
            while selectors and selectors[0] in (str(i), step.get('label')):
                selectors.pop(0)
            if not selectors:
                return
        raise ControlError('STEP_NOT_FOUND')


class Stop(Exception):
    pass


class Run:
    def __init__(self, device, directory, variables):
        self.device, self.directory, self.variables = device, directory, variables
        self.summary = dict(status='FAIL', runDir=str(directory), assertions=0, errors=0, nextStepIndex=0)
        self.latencies = []

    def boundary(self):
        if (self.directory / 'stop').exists():
            raise Stop
        if time.monotonic() >= self.device.deadline:
            raise ControlError('DURATION_EXCEEDED')

    def execute(self, step):
        op = step['op']
        if op == 'probe':
            return self.device.probe()
        if op in ('frame_metrics', 'system_metrics', 'reset_frame_metrics'):
            return self.device.call(op.removeprefix('reset_'), {'reset': op.startswith('reset_')})
        if op == 'assert':
            target = step['target']
            source = self.device.call(target, {}) if target in PROBES and target not in self.variables else self.variables[target]
            self.summary['assertions'] += 1
            if not matches(source, step, step['field']):
                raise ControlError('ASSERT_FAILED')
            return source
        if op == 'sleep':
            duration = positive(step['ms']) / 1000
            if duration > self.device.deadline - time.monotonic():
                raise ControlError('DURATION_EXCEEDED')
            time.sleep(duration)
            return None
        args = step.get('args', {})
        if not isinstance(args, dict):
            raise ValueError('expected args object')
        if op == 'wait':
            previous = self.device.deadline
            self.device.deadline = min(previous, time.monotonic() + positive(step['timeoutMs']) / 1000)
            try:
                while True:
                    self.boundary()
                    start = time.monotonic()
                    value = self.device.call(step['method'], args)
                    if step.get('untilExpr') == 'all_terminal':
                        ready = all(w['terminal'] is True for w in value['workers'])
                    else:
                        ready = matches(value, step, step['untilField'])
                    if ready:
                        return value
                    time.sleep(min(time.monotonic() - start, max(0, self.device.deadline - time.monotonic())))
            finally:
                self.device.deadline = previous
        if op in ('backup', 'restore_verify'):
            if op == 'backup':
                snapshot = self.device.call('admin.backup', args)
                self.variables['backup'] = snapshot
                return snapshot
            snapshot = self.variables['backup']
            result = self.device.call('admin.restore', dict(args, snapshotId=snapshot['snapshotId'], verifyOnly=True))
            if any(snapshot[k] != result[k] for k in ('eventSeq', 'projectionHash')):
                raise ControlError('RESTORE_MISMATCH')
            return result
        if op != 'call':
            raise ControlError('INVALID_OP')
        args.setdefault('idempotencyKey', uuid.uuid4().hex)
        return self.device.call(step['method'], args)

    def record(self, event):
        with (self.directory / 'steps.jsonl').open('a', encoding='utf8') as output:
            print(json.dumps(event), file=output)

    def diagnostics(self, reason):
        with (self.directory / 'diag-slice.log').open('a', encoding='utf8') as output:
            print(datetime.now().isoformat(), reason, file=output)

    def run(self, spec, opts):
        summary = self.summary
        ready = False
        self.record({'op': 'preflight'})
        self.diagnostics('START')
        try:
            limit = opts.max_duration_sec if opts.max_duration_sec is not None else spec.get('maxDurationSec')
            if limit is not None:
                self.device.deadline = time.monotonic() + positive(limit)
            errors = opts.max_errors if opts.max_errors is not None else spec.get('maxErrors')
            if errors is not None:
                positive(errors)
            validate_plan(spec['steps'], opts)
            self.boundary()
            self.device.probe()
            ready = True
            for metric in ('frame_metrics', 'system_metrics'):
                self.device.call(metric, {'reset': True})
            started = opts.start_at is None
            for i, raw in enumerate(flatten(spec['steps'], opts.repeat)):
                self.boundary()
                selectors = (str(i), raw.get('label'))
                started = started or opts.start_at in selectors
                if not started:
                    continue
                summary['nextStepIndex'] = i
                if raw['op'] == 'breakpoint' or (opts.stop_at is not None and opts.stop_at in selectors):
                    summary.update(status='BREAKPOINT', nextStepIndex=i + int(raw['op'] == 'breakpoint'))
                    self.record(dict(index=i, status='BREAKPOINT'))
                    break
                start = time.monotonic()
                event = dict(index=i, op=raw['op'])
                try:
                    step = expand(raw, self.variables)
                    event['args'] = redact(step.get('args'))
                    result = self.execute(step)
                    self.variables['last'] = result
                    if 'saveAs' in step:
                        self.variables[step['saveAs']] = result
                    event.update(status='PASS', result=redact(result))
                except ERRORS as error:
                    event.update(status='FAIL', error=reason(error))
                    summary['errors'] += 1
                    if opts.keep_on_fail or spec.get('stopOnFail', True) or (errors and summary['errors'] >= errors):
                        raise
                finally:
                    event['ms'] = (time.monotonic() - start) * 1000
                    self.latencies.append(event['ms'])
                    self.record(event)
                summary['nextStepIndex'] = i + 1
            else:
                if not started or opts.stop_at is not None:
                    raise ControlError('STEP_NOT_FOUND')
                summary['status'] = 'FAIL' if summary['errors'] else 'PASS'
            if summary['status'] == 'PASS':
                for metric in ('frame_metrics', 'system_metrics'):
                    self.boundary()
                    summary[metric] = self.device.call(metric, {})
        except Stop:
            summary['status'] = 'STOPPED'
        except ERRORS as error:
            summary.update(status='FAIL', error=reason(error))
            self.diagnostics(reason(error))
        if ready and summary['status'] in ('FAIL', 'BREAKPOINT'):
            try:
                self.device.screenshot(self.directory / 'screenshots' / 'screen.png')
            except ERRORS as error:
                self.diagnostics(reason(error))
        if ready and summary['status'] != 'STOPPED':
            try:
                for line in self.device.diagnostics():
                    self.diagnostics(line)
            except ERRORS as error:
                self.diagnostics(reason(error))
        if self.latencies:
            summary['medianStepMs'] = statistics.median(self.latencies)
        self.diagnostics(summary['status'])
        (self.directory / 'summary.json').write_text(json.dumps(summary), encoding='utf8')
        return summary


def reason(error):
    return str(error) if isinstance(error, ControlError) else type(error).__name__


def identifier(value):
    if not re.fullmatch(r'[\w-]+', value):
        raise ControlError('INVALID_IDENTIFIER')
    return value


def archive(root, scene, owner):
    name = f'{datetime.now():%Y%m%d-%H%M%S}_{identifier(scene)}_{identifier(owner)}_{uuid.uuid4().hex}'
    directory = root / name
    directory.mkdir(parents=True)
    return directory


def rotate(root):
    complete = sorted(p for p in root.iterdir() if re.fullmatch(r'\d{8}-\d{6}_[\w-]+_[0-9a-f]{32}', p.name)
                      and p.resolve().parent == root.resolve() and (p / 'summary.json').is_file())
    for path in complete[:-50]:
        shutil.rmtree(path)


def compare(root, base, target):
    def numbers(data, prefix=''):
        for key, item in data.items():
            if isinstance(item, dict):
                yield from numbers(item, prefix + key + '.')
            elif type(item) in (int, float):
                yield prefix + key, item
    a, b = [dict(numbers(json.loads((root / identifier(name) / 'summary.json').read_text(encoding='utf8'))))
            for name in (base, target)]
    return {key: b[key] - a[key] for key in sorted(a.keys() & b.keys())}


def self_test():
    class Fake:
        deadline = float('inf')

        def probe(self):
            return {}

        def call(self, method, args):
            if method == 'run.status':
                assert args['runId'] == 'secret'
                return {'state': 'Completed'}
            return {'runId': 'secret'} if method == 'chat.send' else {}

        def diagnostics(self):
            return ['test diagnostic']

        def screenshot(self, path):
            path.parent.mkdir()
            path.touch()

    with tempfile.TemporaryDirectory() as temp:
        root = Path(temp)
        opts = argparse.Namespace(repeat=1, start_at=None, stop_at=None, max_duration_sec=None,
                                  max_errors=None, keep_on_fail=True)
        spec = dict(steps=[dict(call('chat.send'), saveAs='run'),
                           dict(op='wait', method='run.status', args={'runId': '${run.runId}'},
                                timeoutMs=5000, untilField='state', eq='Completed'),
                           dict(op='repeat', times=2, steps=[dict(op='assert', target='last', field='state', eq='Completed')])])
        path = archive(root, 'test', 'owner')
        result = Run(Fake(), path, {}).run(spec, opts)
        assert result['status'] == 'PASS' and result['assertions'] == 2
        assert 'secret' not in (path / 'steps.jsonl').read_text()
        assert compare(root, path.name, path.name)['medianStepMs'] == 0
        for mode in ('BREAKPOINT', 'STOPPED', 'FAIL'):
            path = archive(root, 'test', 'owner')
            if mode == 'STOPPED':
                (path / 'stop').touch()
            step = dict(op='breakpoint') if mode == 'BREAKPOINT' else dict(op='assert', target='last', field='state', eq='bad')
            assert Run(Fake(), path, {}).run(dict(steps=[step]), opts)['status'] == mode
        for _ in range(50):
            (archive(root, 'test', 'owner') / 'summary.json').touch()
        rotate(root)
        assert len(list(root.iterdir())) == 50
    print('PASS')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('scene', nargs='?', choices=[*SCENES, 'run', 'compare', 'stop'])
    parser.add_argument('--self-test', action='store_true')
    parser.add_argument('--release', action='store_true')
    parser.add_argument('--keep-on-fail', action='store_true')
    parser.add_argument('--redact', action='store_true', default=True, help='archives are always redacted')
    parser.add_argument('--repeat', type=int, default=1)
    parser.add_argument('--owner', default='local')
    for name in ('serial', 'spec', 'start-at', 'stop-at', 'base', 'target', 'bindings'):
        parser.add_argument('--' + name)
    for name in ('max-errors', 'max-duration-sec'):
        parser.add_argument('--' + name, type=int)
    opts = parser.parse_args()
    if opts.self_test:
        return self_test()
    root = home() / 'test-runs'
    if opts.scene == 'compare':
        print(json.dumps(compare(root, opts.base, opts.target)))
        return
    if not opts.scene:
        parser.error('expected scene')
    serial = serial_for(opts.serial)
    lock = device_path(serial)
    active = lock.with_suffix('.active')
    if opts.scene == 'stop':
        directory = root / identifier(active.read_text(encoding='utf8'))
        (directory / 'stop').touch()
        print('STOP_REQUESTED')
        return
    spec = (json.loads(Path(opts.spec).read_text(encoding='utf-8-sig')) if opts.scene == 'run'
            else dict(name=opts.scene, steps=SCENES[opts.scene]))
    variables = json.loads(sys.stdin.read() if opts.bindings == '-' else opts.bindings) if opts.bindings else {}
    with exclusive(lock):
        device = Device(serial, opts.release)
        directory = archive(root, spec['name'], opts.owner)
        active.write_text(directory.name, encoding='utf8')
        try:
            summary = Run(device, directory, variables).run(spec, opts)
        finally:
            active.unlink()
        rotate(root)
        print(json.dumps(summary, ensure_ascii=False))
        return int(summary['status'] == 'FAIL')


if __name__ == '__main__':
    try:
        sys.exit(main())
    except ERRORS as error:
        sys.exit(reason(error))
