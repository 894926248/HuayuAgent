"""Enforce four-layer unidirectional DAG for Rust crates and Android modules (Python 3.11+, stdlib only)."""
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

# Authoritative 14-crate DAG from docs/architecture/v1-full-blueprint.md
RUST_ALLOWED_DEPS: dict[str, tuple[int, frozenset[str]]] = {
    # Layer 0
    'huayu-agent-types': (0, frozenset()),
    'huayu-agent-events': (0, frozenset({'huayu-agent-types'})),
    'huayu-agent-ports': (0, frozenset({'huayu-agent-types', 'huayu-agent-events'})),
    # Layer 1
    'huayu-agent-chat': (1, frozenset({'huayu-agent-types', 'huayu-agent-events', 'huayu-agent-ports'})),
    'huayu-agent-orchestration': (1, frozenset({'huayu-agent-types', 'huayu-agent-events', 'huayu-agent-ports'})),
    'huayu-agent-workers': (1, frozenset({'huayu-agent-types', 'huayu-agent-events', 'huayu-agent-ports'})),
    'huayu-agent-automations': (1, frozenset({'huayu-agent-types', 'huayu-agent-events', 'huayu-agent-ports'})),
    'huayu-agent-artifacts': (1, frozenset({'huayu-agent-types', 'huayu-agent-events', 'huayu-agent-ports'})),
    'huayu-agent-skills': (1, frozenset({'huayu-agent-types', 'huayu-agent-events', 'huayu-agent-ports'})),
    # Layer 2
    'huayu-agent-storage': (2, frozenset({'huayu-agent-types', 'huayu-agent-events', 'huayu-agent-ports'})),
    'huayu-agent-providers': (2, frozenset({'huayu-agent-types', 'huayu-agent-events', 'huayu-agent-ports'})),
    'huayu-agent-mcp': (2, frozenset({'huayu-agent-types', 'huayu-agent-events', 'huayu-agent-ports'})),
    'huayu-agent-rpc': (2, frozenset({
        'huayu-agent-types',
        'huayu-agent-events',
        'huayu-agent-ports',
        'huayu-agent-chat',
        'huayu-agent-orchestration',
        'huayu-agent-workers',
        'huayu-agent-automations',
        'huayu-agent-artifacts',
        'huayu-agent-skills',
        'huayu-agent-storage',
        'huayu-agent-providers',
        'huayu-agent-mcp',
    })),
    # Layer 3
    'huayu-agent-ffi': (3, frozenset({'huayu-agent-rpc', 'huayu-agent-types', 'huayu-agent-events'})),
}

BANNED_L0_EXTERNAL_CRATES = frozenset({
    'redb',
    'rusqlite',
    'libsqlite3-sys',
    'sqlx',
    'sqlx-sqlite',
    'sled',
    'rocksdb',
    'tokio',
    'async-std',
    'smol',
    'reqwest',
    'hyper',
    'axum',
    'tonic',
    'ureq',
    'rustls',
    'openssl',
    'native-tls',
    'uniffi',
    'jni',
    'ndk',
    'windows-sys',
    'libc',
    'nix',
})

BANNED_L1_EXTERNAL_CRATES = frozenset({
    'redb',
    'rusqlite',
    'libsqlite3-sys',
    'sqlx',
    'sqlx-sqlite',
    'reqwest',
    'hyper',
    'axum',
    'tonic',
    'ureq',
    'rustls',
    'openssl',
    'uniffi',
    'jni',
    'ndk',
})

# Authoritative 12-module Android DAG from docs/architecture/v1-full-blueprint.md
ANDROID_ALLOWED_DEPS: dict[str, frozenset[str]] = {
    'design-dawn': frozenset(),
    'core-bridge': frozenset(),
    'feature-chat': frozenset({'design-dawn', 'core-bridge'}),
    'feature-items': frozenset({'design-dawn', 'core-bridge'}),
    'feature-workers': frozenset({'design-dawn', 'core-bridge'}),
    'feature-automations': frozenset({'design-dawn', 'core-bridge'}),
    'feature-artifacts': frozenset({'design-dawn', 'core-bridge'}),
    'platform-keepalive': frozenset({'core-bridge'}),
    'platform-shizuku': frozenset({'core-bridge'}),
    'platform-termux': frozenset({'core-bridge'}),
    'platform-browser': frozenset({'design-dawn', 'core-bridge'}),
    'debug-api': frozenset({'core-bridge'}),
    'app': frozenset({
        'design-dawn',
        'core-bridge',
        'feature-chat',
        'feature-items',
        'feature-workers',
        'feature-automations',
        'feature-artifacts',
        'platform-keepalive',
        'platform-shizuku',
        'platform-termux',
        'platform-browser',
        'debug-api',
    }),
}

PROJECT_DEP_RE = re.compile(r'project\s*\(\s*["\'](?::android)?:([a-zA-Z0-9_-]+)["\']\s*\)')
FORBID_UNSAFE_RE = re.compile(r'#!\s*\[\s*forbid\s*\(\s*unsafe_code\s*\)\s*\]')
PLATFORM_CFG_RE = re.compile(r'#\[\s*cfg\s*\(\s*(?:windows|unix|target_os\b)')
STD_OS_RE = re.compile(r'\bstd::os::(?:windows|unix)\b')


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


def _iter_deps(data: dict, include_dev: bool = False):
    dep_sections = {'dependencies', 'build-dependencies'}
    if include_dev:
        dep_sections.add('dev-dependencies')
    for key, table in data.items():
        if not isinstance(table, dict):
            continue
        if key in dep_sections:
            for alias, spec in table.items():
                if isinstance(spec, dict):
                    name = spec.get('package', alias.split(':')[0])
                else:
                    name = alias.split(':')[0]
                yield name, spec
        elif key == 'target':
            for target_tbl in table.values():
                if isinstance(target_tbl, dict):
                    yield from _iter_deps(target_tbl, include_dev=include_dev)


def _iter_code_lines(text: str):
    in_block = False
    for lineno, line in enumerate(text.splitlines(), 1):
        stripped = line.lstrip()
        if in_block:
            end = stripped.find('*/')
            if end == -1:
                continue
            stripped = stripped[end + 2:].lstrip()
            in_block = False
        if stripped.startswith('//'):
            continue
        if stripped.startswith('/*'):
            end = stripped.find('*/', 2)
            if end == -1:
                in_block = True
                continue
            stripped = stripped[end + 2:].lstrip()
            if not stripped:
                continue
        yield lineno, stripped


def _find_cycles(graph: dict[str, set[str]]) -> list[list[str]]:
    color: dict[str, int] = {}  # 0=unvisited, 1=visiting, 2=done
    stack: list[str] = []
    cycles: list[list[str]] = []

    def dfs(node: str) -> None:
        color[node] = 1
        stack.append(node)
        for nxt in sorted(graph.get(node, set())):
            state = color.get(nxt, 0)
            if state == 1:
                idx = stack.index(nxt)
                cycles.append(stack[idx:] + [nxt])
            elif state == 0 and nxt in graph:
                dfs(nxt)
        stack.pop()
        color[node] = 2

    for node in sorted(graph):
        if color.get(node, 0) == 0:
            dfs(node)
    return cycles


def _check_rust(root: Path, errors: list[str]) -> tuple[int, int]:
    root_cargo = root / 'Cargo.toml'
    if not root_cargo.is_file():
        errors.append('missing root Cargo.toml')
        return 0, 0
    tomllib.loads(root_cargo.read_text(encoding='utf-8-sig'))

    crates_dir = root / 'crates'
    if not crates_dir.is_dir():
        return 1, 0

    scanned = 1
    graph: dict[str, set[str]] = {}
    present_crates = 0

    for manifest in sorted(crates_dir.glob('*/Cargo.toml')):
        if not manifest.is_file():
            continue
        scanned += 1
        present_crates += 1
        rel = _rel(root, manifest)
        data = tomllib.loads(manifest.read_text(encoding='utf-8-sig'))
        pkg = data.get('package', {})
        crate_name = pkg.get('name', '') if isinstance(pkg, dict) else ''
        if not crate_name:
            errors.append(f'{rel}: missing [package].name')
            continue

        graph.setdefault(crate_name, set())
        rule = RUST_ALLOWED_DEPS.get(crate_name)
        if rule is None and rel == 'crates/hyvm-guest/Cargo.toml' and crate_name == 'huayu-agent-hyvm-guest':
            # Microdroid payload is an intentionally isolated standalone crate, not a DAG node.
            for dep_name, _ in _iter_deps(data, include_dev=False):
                if dep_name.startswith('huayu-agent-'):
                    errors.append(f'{rel}: standalone guest payload cannot depend on {dep_name}')
            continue
        if rule is None:
            errors.append(f'{rel}: unknown crate {crate_name!r} not in 14-crate DAG matrix')
            continue
        layer, allowed_internal = rule

        for dep_name, _ in _iter_deps(data, include_dev=False):
            if dep_name in RUST_ALLOWED_DEPS or dep_name.startswith('huayu-agent-'):
                graph[crate_name].add(dep_name)
                if dep_name not in allowed_internal:
                    dep_layer = RUST_ALLOWED_DEPS.get(dep_name, (-1, frozenset()))[0]
                    errors.append(
                        f'{rel}: forbidden DAG edge {crate_name} (L{layer}) -> {dep_name} (L{dep_layer})'
                    )
            else:
                if layer == 0 and dep_name in BANNED_L0_EXTERNAL_CRATES:
                    errors.append(f'{rel}: Layer 0 crate {crate_name} cannot depend on {dep_name}')
                elif layer == 1 and dep_name in BANNED_L1_EXTERNAL_CRATES:
                    errors.append(f'{rel}: Layer 1 crate {crate_name} cannot depend on {dep_name}')

        if layer == 0:
            crate_root = manifest.parent
            lib_rs = crate_root / 'src' / 'lib.rs'
            if lib_rs.is_file():
                lib_text = lib_rs.read_text(encoding='utf-8-sig')
                if not FORBID_UNSAFE_RE.search(lib_text):
                    errors.append(f'{_rel(root, lib_rs)}: Layer 0 crate missing #![forbid(unsafe_code)]')
            for rs_file in _walk_files(crate_root / 'src'):
                if rs_file.suffix.lower() != '.rs':
                    continue
                scanned += 1
                rs_rel = _rel(root, rs_file)
                text = rs_file.read_text(encoding='utf-8-sig')
                for lineno, line in _iter_code_lines(text):
                    match = PLATFORM_CFG_RE.search(line) or STD_OS_RE.search(line)
                    if match:
                        errors.append(f'{rs_rel}:{lineno}: Layer 0 forbids platform code ({match.group(0)})')

    for cycle in _find_cycles(graph):
        errors.append(f'rust DAG cycle detected: {" -> ".join(cycle)}')

    return scanned, present_crates


def _check_android(root: Path, errors: list[str]) -> tuple[int, int]:
    android_dir = root / 'android'
    if not android_dir.is_dir():
        return 0, 0

    scanned = 0
    present_modules = 0
    graph: dict[str, set[str]] = {}

    for pattern in ('*/build.gradle.kts', '*/build.gradle'):
        for gradle_file in sorted(android_dir.glob(pattern)):
            if not gradle_file.is_file():
                continue
            scanned += 1
            present_modules += 1
            mod_name = gradle_file.parent.name
            rel = _rel(root, gradle_file)
            graph.setdefault(mod_name, set())

            allowed = ANDROID_ALLOWED_DEPS.get(mod_name)
            if allowed is None:
                errors.append(f'{rel}: unknown Android module {mod_name!r} not in 12-module DAG matrix')
                continue

            text = gradle_file.read_text(encoding='utf-8-sig')
            for lineno, line in _iter_code_lines(text):
                for match in PROJECT_DEP_RE.finditer(line):
                    dep_mod = match.group(1)
                    graph[mod_name].add(dep_mod)
                    if dep_mod not in allowed:
                        errors.append(f'{rel}:{lineno}: forbidden Android DAG edge {mod_name} -> {dep_mod}')

    for cycle in _find_cycles(graph):
        errors.append(f'android DAG cycle detected: {" -> ".join(cycle)}')

    return scanned, present_modules


def check(args: argparse.Namespace) -> dict:
    root: Path = args.root
    errors: list[str] = []
    rust_scanned, rust_crates = _check_rust(root, errors)
    android_scanned, android_modules = _check_android(root, errors)

    return {
        'gate': 'check_dag_boundaries',
        'planned_crates': len(RUST_ALLOWED_DEPS),
        'present_crates': rust_crates,
        'planned_android_modules': len(ANDROID_ALLOWED_DEPS),
        'present_android_modules': android_modules,
        'scanned': rust_scanned + android_scanned,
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
    base_cargo = {'Cargo.toml': '[workspace]\nmembers = []\n'}
    cases = [
        (
            'l0_reverse_dep_to_l1',
            {
                **base_cargo,
                'crates/types/Cargo.toml': '[package]\nname = "huayu-agent-types"\nversion = "0.1.0"\n[dependencies]\nhuayu-agent-chat = { path = "../chat" }\n',
                'crates/types/src/lib.rs': '#![forbid(unsafe_code)]\n',
            },
            'huayu-agent-types (L0) -> huayu-agent-chat (L1)',
        ),
        (
            'l0_banned_http_dep',
            {
                **base_cargo,
                'crates/ports/Cargo.toml': '[package]\nname = "huayu-agent-ports"\nversion = "0.1.0"\n[dependencies]\nreqwest = "0.12"\n',
                'crates/ports/src/lib.rs': '#![forbid(unsafe_code)]\n',
            },
            'cannot depend on reqwest',
        ),
        (
            'l0_missing_forbid_unsafe',
            {
                **base_cargo,
                'crates/types/Cargo.toml': '[package]\nname = "huayu-agent-types"\nversion = "0.1.0"\n',
                'crates/types/src/lib.rs': 'pub struct BotId(String);\n',
            },
            'missing #![forbid(unsafe_code)]',
        ),
        (
            'l0_std_os_unix',
            {
                **base_cargo,
                'crates/events/Cargo.toml': '[package]\nname = "huayu-agent-events"\nversion = "0.1.0"\n',
                'crates/events/src/lib.rs': '#![forbid(unsafe_code)]\nuse std::os::unix::fs::PermissionsExt;\n',
            },
            'std::os::unix',
        ),
        (
            'l1_sibling_dep',
            {
                **base_cargo,
                'crates/chat/Cargo.toml': '[package]\nname = "huayu-agent-chat"\nversion = "0.1.0"\n[dependencies]\nhuayu-agent-workers = { path = "../workers" }\n',
            },
            'huayu-agent-chat (L1) -> huayu-agent-workers (L1)',
        ),
        (
            'rust_cycle',
            {
                **base_cargo,
                'crates/storage/Cargo.toml': '[package]\nname = "huayu-agent-storage"\nversion = "0.1.0"\n[dependencies]\nhuayu-agent-rpc = { path = "../rpc" }\n',
                'crates/rpc/Cargo.toml': '[package]\nname = "huayu-agent-rpc"\nversion = "0.1.0"\n[dependencies]\nhuayu-agent-storage = { path = "../storage" }\n',
            },
            'rust DAG cycle detected',
        ),
        (
            'android_feature_to_feature',
            {
                **base_cargo,
                'android/feature-chat/build.gradle.kts': 'dependencies { implementation(project(":feature-items")) }\n',
            },
            'feature-chat -> feature-items',
        ),
        (
            'android_cycle',
            {
                **base_cargo,
                'android/core-bridge/build.gradle.kts': 'dependencies { implementation(project(":app")) }\n',
                'android/app/build.gradle.kts': 'dependencies { implementation(project(":core-bridge")) }\n',
            },
            'android DAG cycle detected',
        ),
        (
            'clean_dag',
            {
                **base_cargo,
                'crates/types/Cargo.toml': '[package]\nname = "huayu-agent-types"\nversion = "0.1.0"\n[dependencies]\nserde = "1.0"\n',
                'crates/types/src/lib.rs': '#![forbid(unsafe_code)]\n// Avoid std::os::unix here\npub struct BotId(String);\n',
                'crates/events/Cargo.toml': '[package]\nname = "huayu-agent-events"\nversion = "0.1.0"\n[dependencies]\nhuayu-agent-types = { path = "../types" }\n',
                'crates/events/src/lib.rs': '#![forbid(unsafe_code)]\n',
                'crates/ports/Cargo.toml': '[package]\nname = "huayu-agent-ports"\nversion = "0.1.0"\n[dependencies]\nhuayu-agent-types = { path = "../types" }\nhuayu-agent-events = { path = "../events" }\n',
                'crates/ports/src/lib.rs': '#![forbid(unsafe_code)]\n',
                'crates/chat/Cargo.toml': '[package]\nname = "huayu-agent-chat"\nversion = "0.1.0"\n[dependencies]\nhuayu-agent-types = { path = "../types" }\nhuayu-agent-events = { path = "../events" }\nhuayu-agent-ports = { path = "../ports" }\n',
                'crates/rpc/Cargo.toml': '[package]\nname = "huayu-agent-rpc"\nversion = "0.1.0"\n[dependencies]\nhuayu-agent-chat = { path = "../chat" }\n',
                'crates/ffi/Cargo.toml': '[package]\nname = "huayu-agent-ffi"\nversion = "0.1.0"\n[dependencies]\nhuayu-agent-rpc = { path = "../rpc" }\n',
                'android/design-dawn/build.gradle.kts': 'dependencies {}\n',
                'android/core-bridge/build.gradle.kts': 'dependencies {}\n',
                'android/feature-chat/build.gradle.kts': 'dependencies { implementation(project(":design-dawn")); implementation(project(":core-bridge")) }\n',
                'android/app/build.gradle.kts': 'dependencies { implementation(project(":feature-chat")); implementation(project(":design-dawn")); implementation(project(":core-bridge")) }\n',
            },
            None,
        ),
    ]
    for name, files, expected in cases:
        _run_fixture(name, files, expected)
    return {'gate': 'check_dag_boundaries', 'fixtures': len(cases), 'errors': []}


def main() -> int:
    cli = argparse.ArgumentParser(description='Enforce HuayuAgent four-layer unidirectional DAG.')
    cli.add_argument('--root', type=Path, default=ROOT)
    cli.add_argument('--json', action='store_true')
    cli.add_argument('--self-test', action='store_true')
    args = cli.parse_args()

    try:
        args.root = args.root.resolve(strict=True)
        report = self_test() if args.self_test else check(args)
    except (OSError, ValueError, KeyError, TypeError, AssertionError, tomllib.TOMLDecodeError) as exc:
        report = {'gate': 'check_dag_boundaries', 'errors': [f'{type(exc).__name__}: {exc}']}

    report['ok'] = not report['errors']
    print(json.dumps(report, ensure_ascii=True, indent=None if args.json else 2))
    return 0 if report['ok'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
