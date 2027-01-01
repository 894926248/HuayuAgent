"""Validate Harness2 config, H0 red-zone byte budgets, and zero rikka code/package references (Python 3.11+, stdlib only)."""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
import tempfile

sys.dont_write_bytecode = True

ROOT = Path(__file__).resolve().parents[2]

SKIP_DIRS = frozenset({
    '.git',
    '.gradle',
    'node_modules',
    'target',
    'build',
    '__pycache__',
})

CODE_EXTS = frozenset({
    '.rs',
    '.kt',
    '.java',
    '.kts',
    '.gradle',
    '.xml',
    '.toml',
    '.json',
    '.yaml',
    '.yml',
    '.py',
    '.ps1',
    '.sh',
    '.properties',
    '.cfg',
    '.ini',
    '.txt',
})

# Any occurrence of "rikka" in code/config/build/resource files is banned.
CODE_RIKKA_RE = re.compile(r'rikka', re.IGNORECASE)

# In Markdown docs, allow compliance prose forbidding rikka, but ban concrete
# package/module/path/repository references.
MD_RIKKA_REF_RE = re.compile(
    r'(?:\b(?:com|dev|io|org|net)\.rikka\b'
    r'|rikka[\\/]'
    r'|软件开发[\\/]+rikka'
    r'|\brikka[_-][a-z0-9]+)',
    re.IGNORECASE,
)


def _is_link_or_junction(path: Path) -> bool:
    if path.is_symlink():
        return True
    is_junction = getattr(path, 'is_junction', None)
    if callable(is_junction) and is_junction():
        return True
    if os.name == 'nt':
        try:
            attrs = os.lstat(path).st_file_attributes
            return bool(attrs & stat.FILE_ATTRIBUTE_REPARSE_POINT)
        except (AttributeError, OSError):
            return False
    return False


def _walk_files(base: Path):
    if not base.is_dir():
        return
    for path in sorted(base.iterdir()):
        if path.is_dir():
            if path.name not in SKIP_DIRS and not _is_link_or_junction(path):
                yield from _walk_files(path)
        else:
            yield path


def _rel(root: Path, path: Path) -> str:
    try:
        return path.resolve().relative_to(root.resolve()).as_posix()
    except ValueError:
        return path.as_posix()


def _check_config_and_budget(root: Path, errors: list[str]) -> dict:
    config_path = root / '.harness2' / 'config.json'
    if not config_path.is_file():
        errors.append('missing .harness2/config.json')
        return {}

    raw = config_path.read_text(encoding='utf-8-sig')
    cfg = json.loads(raw)
    if not isinstance(cfg, dict):
        errors.append('.harness2/config.json must be a JSON object')
        return {}

    if cfg.get('schema_version') != 2:
        errors.append(f'.harness2/config.json: expected schema_version == 2, got {cfg.get("schema_version")!r}')
    if cfg.get('architecture') != 'Harness2':
        errors.append(f'.harness2/config.json: expected architecture == "Harness2", got {cfg.get("architecture")!r}')
    for key in ('project_name', 'project_slug'):
        val = cfg.get(key)
        if not isinstance(val, str) or not val.strip():
            errors.append(f'.harness2/config.json: missing non-empty {key}')

    red_zone = cfg.get('h0_red_zone')
    sizes: dict[str, int] = {}
    if not isinstance(red_zone, dict):
        errors.append('.harness2/config.json: missing h0_red_zone object')
    else:
        max_bytes = red_zone.get('max_bytes')
        files = red_zone.get('files')
        if not isinstance(max_bytes, int) or max_bytes <= 0:
            errors.append(f'.harness2/config.json: h0_red_zone.max_bytes must be positive int, got {max_bytes!r}')
            max_bytes = 5120
        if not isinstance(files, list) or not files:
            errors.append('.harness2/config.json: h0_red_zone.files must be a non-empty list')
            files = []
        for required in ('AGENTS.md', 'REVIEW.md'):
            if required not in files:
                errors.append(f'.harness2/config.json: h0_red_zone.files must include {required}')
        for rel_file in files:
            if not isinstance(rel_file, str):
                errors.append(f'.harness2/config.json: invalid h0_red_zone file entry {rel_file!r}')
                continue
            target = root / rel_file
            if not target.is_file():
                errors.append(f'h0_red_zone file missing: {rel_file}')
                continue
            size = target.stat().st_size
            sizes[rel_file] = size
            if size > max_bytes:
                errors.append(f'h0_red_zone budget exceeded: {rel_file} is {size} bytes (max {max_bytes})')

    green_zone = cfg.get('loop2_green_zone')
    if not isinstance(green_zone, dict):
        errors.append('.harness2/config.json: missing loop2_green_zone object')
    else:
        if not isinstance(green_zone.get('enabled'), bool):
            errors.append('.harness2/config.json: loop2_green_zone.enabled must be bool')
        for key in ('experience_json', 'experience_md'):
            ref = green_zone.get(key)
            if isinstance(ref, str) and ref:
                if not (root / ref).is_file():
                    errors.append(f'loop2_green_zone file missing: {ref}')
            else:
                errors.append(f'.harness2/config.json: missing loop2_green_zone.{key}')

    return sizes


def _check_no_rikka(root: Path, errors: list[str]) -> int:
    scanned = 0
    for path in _walk_files(root):
        rel = _rel(root, path)
        if rel == 'scripts/ci/check_harness2.py':
            continue
        suffix = path.suffix.lower()
        if suffix in CODE_EXTS:
            scanned += 1
            try:
                text = path.read_text(encoding='utf-8-sig')
            except UnicodeDecodeError:
                continue
            for lineno, line in enumerate(text.splitlines(), 1):
                match = CODE_RIKKA_RE.search(line)
                if match:
                    errors.append(f'{rel}:{lineno}: forbidden rikka reference {match.group(0)!r}')
        elif suffix == '.md':
            scanned += 1
            try:
                text = path.read_text(encoding='utf-8-sig')
            except UnicodeDecodeError:
                continue
            for lineno, line in enumerate(text.splitlines(), 1):
                match = MD_RIKKA_REF_RE.search(line)
                if match:
                    errors.append(f'{rel}:{lineno}: forbidden rikka code/path reference {match.group(0)!r}')
    return scanned


def check(args: argparse.Namespace) -> dict:
    root: Path = args.root
    errors: list[str] = []
    sizes = _check_config_and_budget(root, errors)
    scanned = _check_no_rikka(root, errors)

    return {
        'gate': 'check_harness2',
        'h0_red_zone_bytes': sizes,
        'scanned': scanned,
        'errors': errors,
    }


def _make_clean_repo() -> dict[str, str]:
    cfg = {
        'schema_version': 2,
        'project_name': 'HuayuAgent',
        'project_slug': 'huayu-agent',
        'architecture': 'Harness2',
        'h0_red_zone': {
            'max_bytes': 5120,
            'files': ['AGENTS.md', 'REVIEW.md'],
        },
        'loop2_green_zone': {
            'enabled': True,
            'experience_json': 'references/experience-library.json',
            'experience_md': 'references/EXPERIENCE.md',
        },
    }
    return {
        '.harness2/config.json': json.dumps(cfg),
        'AGENTS.md': '# AGENTS\nZero rikka legacy code.\n',
        'REVIEW.md': '# REVIEW\nNo rikka isolation violation.\n',
        'references/experience-library.json': '{"schema_version": 2, "lessons": []}\n',
        'references/EXPERIENCE.md': '# Experience\n',
    }


def _run_fixture(name: str, files: dict[str, str], expected: str | None) -> None:
    script = str(Path(__file__).resolve())
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        for rel, content in files.items():
            target = root / rel
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(content, encoding='utf-8')
        proc = subprocess.run(
            [sys.executable, '-B', script, '--root', str(root), '--json'],
            cwd=root,
            capture_output=True,
            text=True,
            check=False,
        )
        try:
            report = json.loads(proc.stdout)
        except json.JSONDecodeError as exc:
            raise AssertionError(f'{name}: invalid json output (rc={proc.returncode}): {proc.stdout!r} {proc.stderr!r}') from exc
        expect_fail = expected is not None
        actual_fail = proc.returncode != 0
        if actual_fail != expect_fail:
            raise AssertionError(f'{name}: expected fail={expect_fail}, got rc={proc.returncode}, report={report}')
        if expected is not None and not any(expected in err for err in report.get('errors', [])):
            raise AssertionError(f'{name}: expected substring {expected!r} in {report.get("errors")}')


def self_test() -> dict:
    oversized = _make_clean_repo()
    oversized['AGENTS.md'] = 'A' * 5121

    rikka_code = _make_clean_repo()
    rikka_code['crates/types/src/lib.rs'] = 'pub const LEGACY: &str = "com.rikka.demo";\n'

    rikka_md_pkg = _make_clean_repo()
    rikka_md_pkg['docs/note.md'] = 'Do not import dev.rikka.shizuku directly.\n'

    bad_cfg = _make_clean_repo()
    bad_cfg['.harness2/config.json'] = '{"schema_version": 1}\n'

    cases = [
        ('missing_config', {'AGENTS.md': '# AGENTS\n', 'REVIEW.md': '# REVIEW\n'}, 'missing .harness2/config.json'),
        ('invalid_schema_version', bad_cfg, 'schema_version == 2'),
        ('h0_budget_exceeded', oversized, 'budget exceeded: AGENTS.md is 5121 bytes (max 5120)'),
        ('rikka_in_rust_code', rikka_code, 'forbidden rikka reference'),
        ('rikka_pkg_in_markdown', rikka_md_pkg, 'forbidden rikka code/path reference'),
        ('clean_harness2', _make_clean_repo(), None),
    ]
    for name, files, expected in cases:
        _run_fixture(name, files, expected)
    return {'gate': 'check_harness2', 'fixtures': len(cases), 'errors': []}


def main() -> int:
    cli = argparse.ArgumentParser(description='Validate Harness2 config, byte budgets, and rikka isolation.')
    cli.add_argument('--root', type=Path, default=ROOT)
    cli.add_argument('--json', action='store_true')
    cli.add_argument('--self-test', action='store_true')
    args = cli.parse_args()

    try:
        args.root = args.root.resolve(strict=True)
        report = self_test() if args.self_test else check(args)
    except (OSError, ValueError, KeyError, TypeError, AssertionError, json.JSONDecodeError) as exc:
        report = {'gate': 'check_harness2', 'errors': [f'{type(exc).__name__}: {exc}']}

    report['ok'] = not report['errors']
    print(json.dumps(report, ensure_ascii=True, indent=None if args.json else 2))
    return 0 if report['ok'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
