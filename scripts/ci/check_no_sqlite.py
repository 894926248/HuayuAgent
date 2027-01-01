"""Reject SQLite / Room / WorkManager dependencies and database files (Python 3.11+, stdlib only)."""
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

BANNED_RUST_CRATES = frozenset({
    'rusqlite',
    'libsqlite3-sys',
    'sqlite',
    'sqlite3-sys',
    'sqlite3-src',
    'sqlx-sqlite',
})

GRADLE_PATTERN = re.compile(
    r'androidx[.:_-]work\b|work[-.]runtime|androidx[.:_-]room\b|room[-.]runtime'
    r'|sqlite[-.]framework|media3[-.]database|androidx\.sqlite',
    re.IGNORECASE,
)

SOURCE_PATTERN = re.compile(
    r'\b(?:WorkManager|RoomDatabase|FrameworkSQLiteOpenHelperFactory'
    r'|StandaloneDatabaseProvider)\b'
)

EXCLUSION_PATTERN = re.compile(
    r'''\bexclude\s*\(\s*(?:group\s*=\s*["']androidx\.media3["']\s*,\s*)?'''
    r'''module\s*=\s*["']media3-database["']\s*\)'''
    r'''|\bexclude\s+(?:group\s*:\s*["']androidx\.media3["']\s*,\s*)?'''
    r'''module\s*:\s*["']media3-database["']'''
)

DB_SUFFIXES = ('.sqlite', '.sqlite3', '.db', '-wal', '-shm')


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


def _iter_cargo_deps(data: dict):
    for key, table in data.items():
        if not isinstance(table, dict):
            continue
        if key in {'dependencies', 'dev-dependencies', 'build-dependencies', 'replace'}:
            for alias, spec in table.items():
                if isinstance(spec, str):
                    spec = {'version': spec}
                elif not isinstance(spec, dict):
                    continue
                crate_name = spec.get('package', alias.split(':')[0])
                yield crate_name, spec
        elif key == 'patch':
            for patches in table.values():
                if isinstance(patches, dict):
                    yield from _iter_cargo_deps({'dependencies': patches})
        else:
            yield from _iter_cargo_deps(table)


def _scan_cargo_file(path: Path, rel: str, errors: list[str]) -> None:
    data = tomllib.loads(path.read_text(encoding='utf-8-sig'))
    if path.name == 'Cargo.lock':
        for pkg in data.get('package', []):
            name = pkg.get('name', '')
            if name in BANNED_RUST_CRATES:
                errors.append(f'{rel}: banned crate {name} in Cargo.lock')
    else:
        pkg = data.get('package')
        if isinstance(pkg, dict) and pkg.get('name') in BANNED_RUST_CRATES:
            errors.append(f'{rel}: banned package {pkg["name"]}')
        for crate_name, _ in _iter_cargo_deps(data):
            if crate_name in BANNED_RUST_CRATES:
                errors.append(f'{rel}: banned crate {crate_name}')


def _strip_line_comment(line: str, suffix: str) -> str:
    stripped = line.lstrip()
    if suffix in {'.rs', '.kt', '.java', '.gradle', '.kts'} and stripped.startswith('//'):
        return ''
    if suffix in {'.toml'} and stripped.startswith('#'):
        return ''
    return line


def _scan_text_file(path: Path, rel: str, pattern: re.Pattern[str], strip_exclusions: bool, errors: list[str]) -> None:
    text = path.read_text(encoding='utf-8-sig')
    if strip_exclusions:
        text = EXCLUSION_PATTERN.sub('', text)
    suffix = path.suffix.lower()
    for lineno, line in enumerate(text.splitlines(), 1):
        code_line = _strip_line_comment(line, suffix)
        if not code_line:
            continue
        if suffix in {'.kt', '.kts'} and code_line.lstrip().startswith('*'):
            continue
        if suffix == '.kts' and code_line.lstrip().startswith('exclude('):
            continue
        match = pattern.search(code_line)
        if match:
            errors.append(f'{rel}:{lineno}: banned token {match.group()}')


def _rel(root: Path, path: Path) -> str:
    try:
        return path.resolve().relative_to(root.resolve()).as_posix()
    except ValueError:
        return path.as_posix()


def _check_rust(root: Path, errors: list[str]) -> int:
    scanned = 0
    for manifest_name in ('Cargo.toml', 'Cargo.lock'):
        root_manifest = root / manifest_name
        if root_manifest.is_file():
            scanned += 1
            _scan_cargo_file(root_manifest, _rel(root, root_manifest), errors)

    crates_dir = root / 'crates'
    for path in _walk_files(crates_dir):
        if path.name in ('Cargo.toml', 'Cargo.lock'):
            scanned += 1
            _scan_cargo_file(path, _rel(root, path), errors)
        elif path.suffix.lower() == '.rs':
            scanned += 1
            _scan_text_file(path, _rel(root, path), SOURCE_PATTERN, False, errors)
    return scanned


def _check_android(root: Path, errors: list[str]) -> int:
    scanned = 0
    android_dir = root / 'android'
    for path in _walk_files(android_dir):
        name = path.name
        if name.endswith(('.gradle', '.gradle.kts', 'gradle.lockfile', 'libs.versions.toml')):
            scanned += 1
            _scan_text_file(path, _rel(root, path), GRADLE_PATTERN, True, errors)
        elif name.endswith(('.kt', '.java')) or name == 'AndroidManifest.xml':
            scanned += 1
            _scan_text_file(path, _rel(root, path), SOURCE_PATTERN, False, errors)
    return scanned


def _check_db_files(root: Path, runtime_dirs: list[Path], errors: list[str]) -> int:
    scanned = 0
    targets = list(runtime_dirs)
    for d in targets:
        if not d.is_dir():
            raise ValueError(f'missing runtime directory: {d}')
        for path in _walk_files(d):
            scanned += 1
            if path.name.lower().endswith(DB_SUFFIXES):
                errors.append(f'runtime database file: {_rel(root, path)}')

    # Also scan repository tree (excluding build/vcs dirs) for stray DB artifacts.
    for path in _walk_files(root):
        if path.name.lower().endswith(DB_SUFFIXES):
            errors.append(f'forbidden database file: {_rel(root, path)}')
    return scanned


def check(args: argparse.Namespace) -> dict:
    root: Path = args.root
    errors: list[str] = []
    scanned = 0

    if args.scope in ('all', 'rust'):
        scanned += _check_rust(root, errors)
    if args.scope in ('all', 'android'):
        scanned += _check_android(root, errors)
    scanned += _check_db_files(root, args.runtime_dir, errors)

    if scanned == 0 and not args.runtime_dir:
        errors.append('no matching Rust or Android inputs found')

    return {
        'gate': 'check_no_sqlite',
        'scope': args.scope,
        'scanned': scanned,
        'errors': errors,
    }


def _run_fixture(name: str, files: dict[str, str], extra_args: list[str], expected: str | None) -> None:
    script = str(Path(__file__).resolve())
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        for rel, content in files.items():
            target = root / rel
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(content, encoding='utf-8')
        proc = subprocess.run(
            [sys.executable, '-B', script, '--root', str(root), '--json', *extra_args],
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
    cases = [
        (
            'renamed_libsqlite3_sys',
            {'Cargo.toml': '[workspace]\n[workspace.dependencies]\ndb = { package = "libsqlite3-sys", version = "0.28" }\n'},
            ['--scope', 'rust'],
            'libsqlite3-sys',
        ),
        (
            'rusqlite_in_crate',
            {'crates/storage/Cargo.toml': '[package]\nname = "huayu-agent-storage"\nversion = "0.1.0"\n[dependencies]\nrusqlite = "0.32"\n'},
            ['--scope', 'rust'],
            'rusqlite',
        ),
        (
            'cargo_lock_sqlx_sqlite',
            {'Cargo.lock': '[[package]]\nname = "sqlx-sqlite"\nversion = "0.8.0"\n'},
            ['--scope', 'rust'],
            'sqlx-sqlite',
        ),
        (
            'android_room_dep',
            {'android/app/build.gradle.kts': 'dependencies { implementation("androidx.room:room-runtime:2.6.1") }\n'},
            ['--scope', 'android'],
            'androidx.room',
        ),
        (
            'android_work_dep',
            {'android/platform-keepalive/build.gradle.kts': 'dependencies { implementation("androidx.work:work-runtime-ktx:2.9.0") }\n'},
            ['--scope', 'android'],
            'androidx.work',
        ),
        (
            'android_workmanager_source',
            {'android/platform-keepalive/src/main/kotlin/KeepAlive.kt': 'val wm = WorkManager.getInstance(ctx)\n'},
            ['--scope', 'android'],
            'WorkManager',
        ),
        (
            'android_media3_database',
            {'android/app/build.gradle.kts': 'implementation("androidx.media3:media3-database:1.4.0")\n'},
            ['--scope', 'android'],
            'media3-database',
        ),
        (
            'runtime_db_wal',
            {'runtime/cache.db-wal': ''},
            ['--scope', 'all', '--runtime-dir', 'runtime'],
            'cache.db-wal',
        ),
        (
            'repo_stray_sqlite',
            {'Cargo.toml': '[workspace]\nmembers = []\n', 'data/old.sqlite': ''},
            ['--scope', 'all'],
            'old.sqlite',
        ),
        (
            'clean_with_exclusion',
            {
                'Cargo.toml': '[workspace]\nmembers = []\n[workspace.dependencies]\nredb = "=5.0.1"\n',
                'android/app/build.gradle.kts': 'configurations.all { exclude(group = "androidx.media3", module = "media3-database") }\n',
            },
            ['--scope', 'all'],
            None,
        ),
    ]
    for name, files, extra_args, expected in cases:
        _run_fixture(name, files, extra_args, expected)
    return {'gate': 'check_no_sqlite', 'fixtures': len(cases), 'errors': []}


def main() -> int:
    cli = argparse.ArgumentParser(description='Reject SQLite, Room, WorkManager, and DB files.')
    cli.add_argument('--root', type=Path, default=ROOT)
    cli.add_argument('--scope', choices=('all', 'rust', 'android'), default='all')
    cli.add_argument('--runtime-dir', type=Path, action='append', default=[])
    cli.add_argument('--json', action='store_true')
    cli.add_argument('--self-test', action='store_true')
    args = cli.parse_args()

    try:
        args.root = args.root.resolve(strict=True)
        resolved_runtime = []
        for rt in args.runtime_dir:
            resolved_runtime.append(rt if rt.is_absolute() else (args.root / rt))
        args.runtime_dir = resolved_runtime
        report = self_test() if args.self_test else check(args)
    except (OSError, ValueError, KeyError, TypeError, AssertionError, tomllib.TOMLDecodeError) as exc:
        report = {'gate': 'check_no_sqlite', 'errors': [f'{type(exc).__name__}: {exc}']}

    report['ok'] = not report['errors']
    print(json.dumps(report, ensure_ascii=True, indent=None if args.json else 2))
    return 0 if report['ok'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
