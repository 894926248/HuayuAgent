"""Reject GPL / AGPL / SSPL / LGPL copyleft licenses and dependencies (Python 3.11+, stdlib only)."""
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
import tomllib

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

COPYLEFT_TOKEN_RE = re.compile(r'\b(?:AGPL|LGPL|GPL|SSPL)(?:[-_.]?\d+(?:\.\d+)*)?(?:[-.](?:only|or-later))?\b', re.IGNORECASE)
GRADLE_COPYLEFT_DEP_RE = re.compile(
    r'(?:ffmpeg-kit-(?:full|min|video|audio)?-?gpl|[-_:]agpl\b|[-_:]sspl\b|[-_:]gpl(?:v?\d)?\b'
    r'|com\.itextpdf:itextpdf\b|org\.gnu\.|org\.hibernate\.|mysql-connector-j\b)',
    re.IGNORECASE,
)
GRADLE_LICENSE_DECL_RE = re.compile(
    r'license\s*[=:(]\s*["\']([^"\']*(?:AGPL|LGPL|GPL|SSPL)[^"\']*)["\']',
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


def _spdx_is_forbidden(expr: str) -> list[str]:
    """Return offending copyleft tokens if an SPDX expression cannot be satisfied without copyleft."""
    if not COPYLEFT_TOKEN_RE.search(expr):
        return []
    # Split top-level OR branches (ignoring nested parens for simplicity).
    or_branches = [b.strip(' ()') for b in re.split(r'\s+OR\s+', expr)]
    if any(branch and not COPYLEFT_TOKEN_RE.search(branch) for branch in or_branches):
        # At least one OR branch is completely copyleft-free (e.g. "MIT OR GPL-2.0-only").
        return []
    return sorted({m.group(0) for m in COPYLEFT_TOKEN_RE.finditer(expr)})


def _check_deny_toml(root: Path, errors: list[str]) -> int:
    deny_path = root / 'deny.toml'
    if not deny_path.is_file():
        errors.append('missing deny.toml')
        return 0
    data = tomllib.loads(deny_path.read_text(encoding='utf-8-sig'))
    licenses = data.get('licenses', {})
    allow = licenses.get('allow', [])
    if not isinstance(allow, list) or not allow:
        errors.append('deny.toml: [licenses].allow must be a non-empty list')
        return 1
    for entry in allow:
        if not isinstance(entry, str):
            errors.append(f'deny.toml: invalid license entry {entry!r}')
            continue
        if COPYLEFT_TOKEN_RE.search(entry):
            errors.append(f'deny.toml: forbidden copyleft license in allow list: {entry}')
    return 1


def _check_cargo_toml(path: Path, rel: str, errors: list[str]) -> None:
    data = tomllib.loads(path.read_text(encoding='utf-8-sig'))
    for section_name, section in (
        ('workspace.package', data.get('workspace', {}).get('package')),
        ('package', data.get('package')),
    ):
        if isinstance(section, dict):
            lic = section.get('license')
            if isinstance(lic, str):
                bad = _spdx_is_forbidden(lic)
                if bad:
                    errors.append(f'{rel}: [{section_name}].license contains copyleft {bad} ({lic!r})')


def _check_cargo_lock(path: Path, rel: str, errors: list[str]) -> None:
    data = tomllib.loads(path.read_text(encoding='utf-8-sig'))
    for pkg in data.get('package', []):
        if not isinstance(pkg, dict):
            continue
        name = pkg.get('name', '<unknown>')
        lic = pkg.get('license')
        if isinstance(lic, str):
            bad = _spdx_is_forbidden(lic)
            if bad:
                errors.append(f'{rel}: package {name} has copyleft license {bad} ({lic!r})')
        if GRADLE_COPYLEFT_DEP_RE.search(name):
            errors.append(f'{rel}: package {name} matches copyleft crate pattern')


def _check_gradle_file(path: Path, rel: str, errors: list[str]) -> None:
    text = path.read_text(encoding='utf-8-sig')
    for lineno, line in enumerate(text.splitlines(), 1):
        stripped = line.lstrip()
        if stripped.startswith('//') or stripped.startswith('/*') or stripped.startswith('*'):
            continue
        dep_match = GRADLE_COPYLEFT_DEP_RE.search(stripped)
        if dep_match:
            errors.append(f'{rel}:{lineno}: copyleft dependency pattern {dep_match.group(0)!r}')
        lic_match = GRADLE_LICENSE_DECL_RE.search(stripped)
        if lic_match:
            bad = _spdx_is_forbidden(lic_match.group(1))
            if bad:
                errors.append(f'{rel}:{lineno}: copyleft license declaration {bad}')


def check(args: argparse.Namespace) -> dict:
    root: Path = args.root
    errors: list[str] = []
    scanned = _check_deny_toml(root, errors)

    for manifest_name in ('Cargo.toml', 'Cargo.lock'):
        p = root / manifest_name
        if p.is_file():
            scanned += 1
            if manifest_name == 'Cargo.toml':
                _check_cargo_toml(p, _rel(root, p), errors)
            else:
                _check_cargo_lock(p, _rel(root, p), errors)

    crates_dir = root / 'crates'
    for path in _walk_files(crates_dir):
        if path.name == 'Cargo.toml':
            scanned += 1
            _check_cargo_toml(path, _rel(root, path), errors)
        elif path.name == 'Cargo.lock':
            scanned += 1
            _check_cargo_lock(path, _rel(root, path), errors)

    android_dir = root / 'android'
    for path in _walk_files(android_dir):
        if path.name.endswith(('.gradle', '.gradle.kts', 'libs.versions.toml')):
            scanned += 1
            _check_gradle_file(path, _rel(root, path), errors)

    return {
        'gate': 'check_no_gpl',
        'scanned': scanned,
        'errors': errors,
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
    clean_deny = '[licenses]\nallow = ["MIT", "Apache-2.0", "BSD-3-Clause"]\n'
    cases = [
        (
            'deny_toml_allows_gpl',
            {'deny.toml': '[licenses]\nallow = ["MIT", "GPL-3.0-only"]\n'},
            'GPL-3.0-only',
        ),
        (
            'cargo_toml_agpl',
            {
                'deny.toml': clean_deny,
                'crates/demo/Cargo.toml': '[package]\nname = "demo"\nversion = "0.1.0"\nlicense = "AGPL-3.0-or-later"\n',
            },
            'AGPL-3.0-or-later',
        ),
        (
            'cargo_toml_and_gpl',
            {
                'deny.toml': clean_deny,
                'Cargo.toml': '[workspace.package]\nlicense = "MIT AND GPL-2.0-only"\n',
            },
            'GPL-2.0-only',
        ),
        (
            'cargo_lock_sspl',
            {
                'deny.toml': clean_deny,
                'Cargo.lock': '[[package]]\nname = "bad-pkg"\nversion = "1.0.0"\nlicense = "SSPL-1.0"\n',
            },
            'SSPL-1.0',
        ),
        (
            'cargo_lock_lgpl',
            {
                'deny.toml': clean_deny,
                'Cargo.lock': '[[package]]\nname = "static-lib"\nversion = "1.0.0"\nlicense = "LGPL-2.1-only"\n',
            },
            'LGPL-2.1-only',
        ),
        (
            'gradle_gpl_artifact',
            {
                'deny.toml': clean_deny,
                'android/app/build.gradle.kts': 'dependencies { implementation("com.arthenica:ffmpeg-kit-full-gpl:6.0") }\n',
            },
            'ffmpeg-kit-full-gpl',
        ),
        (
            'clean_permissive',
            {
                'deny.toml': clean_deny,
                'Cargo.toml': '[workspace.package]\nlicense = "MIT OR Apache-2.0"\n',
                'crates/types/Cargo.toml': '[package]\nname = "huayu-agent-types"\nversion = "0.1.0"\nlicense = "MIT OR GPL-3.0-only"\n',
                'Cargo.lock': '[[package]]\nname = "redb"\nversion = "5.0.1"\nlicense = "Apache-2.0 OR MIT"\n',
                'android/app/build.gradle.kts': '// No GPL deps allowed\nimplementation("androidx.compose.ui:ui:1.7.0")\n',
            },
            None,
        ),
    ]
    for name, files, expected in cases:
        _run_fixture(name, files, expected)
    return {'gate': 'check_no_gpl', 'fixtures': len(cases), 'errors': []}


def main() -> int:
    cli = argparse.ArgumentParser(description='Reject GPL/AGPL/SSPL/LGPL dependencies and licenses.')
    cli.add_argument('--root', type=Path, default=ROOT)
    cli.add_argument('--json', action='store_true')
    cli.add_argument('--self-test', action='store_true')
    args = cli.parse_args()

    try:
        args.root = args.root.resolve(strict=True)
        report = self_test() if args.self_test else check(args)
    except (OSError, ValueError, KeyError, TypeError, AssertionError, tomllib.TOMLDecodeError) as exc:
        report = {'gate': 'check_no_gpl', 'errors': [f'{type(exc).__name__}: {exc}']}

    report['ok'] = not report['errors']
    print(json.dumps(report, ensure_ascii=True, indent=None if args.json else 2))
    return 0 if report['ok'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
