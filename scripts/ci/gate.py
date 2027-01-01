"""Run all HuayuAgent mechanical CI gates in sequence (Python 3.11+, stdlib only)."""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import subprocess
import sys

sys.dont_write_bytecode = True

CI_DIR = Path(__file__).resolve().parent
ROOT = CI_DIR.parents[1]

GATES: tuple[str, ...] = (
    'check_no_sqlite.py',
    'check_no_gpl.py',
    'check_dag_boundaries.py',
    'check_harness2.py',
)


def _run_gate(script_name: str, root: Path, self_test: bool) -> tuple[bool, dict]:
    script_path = CI_DIR / script_name
    cmd = [sys.executable, '-B', str(script_path), '--root', str(root), '--json']
    if self_test:
        cmd.append('--self-test')
    proc = subprocess.run(cmd, cwd=root, capture_output=True, text=True, check=False)
    try:
        report = json.loads(proc.stdout)
    except json.JSONDecodeError:
        report = {
            'gate': script_name,
            'ok': False,
            'errors': [f'non-JSON output (exit {proc.returncode}): {(proc.stderr or proc.stdout).strip()[:400]}'],
        }
    ok = proc.returncode == 0 and bool(report.get('ok', False))
    report['ok'] = ok
    report['returncode'] = proc.returncode
    return ok, report


def _run_all(root: Path, self_test: bool) -> dict:
    results = []
    all_ok = True
    for script_name in GATES:
        ok, report = _run_gate(script_name, root, self_test)
        results.append(report)
        if not ok:
            all_ok = False
    return {
        'mode': 'self-test' if self_test else 'check',
        'ok': all_ok,
        'gates_run': len(results),
        'gates_passed': sum(1 for r in results if r.get('ok')),
        'results': results,
    }


def main() -> int:
    cli = argparse.ArgumentParser(description='Run all HuayuAgent CI gates.')
    cli.add_argument('--root', type=Path, default=ROOT)
    cli.add_argument('--json', action='store_true')
    cli.add_argument('--self-test', action='store_true')
    args = cli.parse_args()

    try:
        root = args.root.resolve(strict=True)
    except OSError as exc:
        summary = {'ok': False, 'errors': [f'{type(exc).__name__}: {exc}']}
        print(json.dumps(summary, ensure_ascii=True, indent=None if args.json else 2))
        return 1

    summary = _run_all(root, args.self_test)

    if args.json:
        print(json.dumps(summary, ensure_ascii=True))
    else:
        mode = summary['mode']
        print(f'HuayuAgent CI gates ({mode}): {summary["gates_passed"]}/{summary["gates_run"]} passed')
        for r in summary['results']:
            status = 'PASS' if r.get('ok') else 'FAIL'
            gate_name = r.get('gate', '?')
            print(f'  [{status}] {gate_name}')
            for err in r.get('errors', []):
                print(f'         - {err}')

    return 0 if summary['ok'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
