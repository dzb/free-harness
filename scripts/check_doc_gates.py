#!/usr/bin/env python3
"""Documentation drift gate (KD-09).

- API paths written in AGENTS/README/docs/*.md must match a registered Route literal.
- A few human-readable counts (DAG nodes, analyst roles, analytics datasets) are
  recomputed from their machine sources.
- Version markers in all build manifests + changelog must match the app version.

This is intentionally a static gate: no server/DB/network needed, so structure CI
can run it in seconds. Runtime counters advertised as "以 /api/tools 为准" are not
duplicated as hardcoded counts.
"""
from __future__ import annotations

import ast
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ROUTES_RE = re.compile(r'Route\.(?:get|post|put|delete|patch)\("([^"]+)"')
DOC_FILES = [ROOT / 'AGENTS.md', ROOT / 'README.md', *sorted((ROOT / 'docs').glob('*.md'))]
# Deliberate prose/historical examples, not live local API paths.
ALLOW = {
    '/api/qt/stock/kline/get': 'external Eastmoney endpoint example',
    '/api/data/v1/get': 'external Eastmoney endpoint example',
    '/api/programmatic': 'docs sentence: /api/program/** is not /api/programmatic',
    '/api/runs/status': 'RunHandle proposal; per-domain status endpoints remain canonical',
    '/api/diagnosis/{code}': 'historical audit record of removed dead route',
    '/api/data/collect/progress': 'historical audit record of removed alias; real path is backfill',
}
failures: list[str] = []


def fail(msg: str) -> None:
    failures.append(msg)


# ── API path gate ───────────────────────────────────────────────────
def routes() -> set[str]:
    out = set()
    for f in ROOT.glob('free-harness-*/src/main/java/**/*.java'):
        try:
            s = f.read_text(encoding='utf-8')
        except Exception:
            continue
        out.update(ROUTES_RE.findall(s))
    return out


def _find_brace(s: str, start: int) -> int:
    depth = 0
    for i in range(start, len(s)):
        if s[i] == '{':
            depth += 1
        elif s[i] == '}':
            depth -= 1
            if depth == 0:
                return i
    return -1


def _split_top(s: str) -> list[str]:
    out, buf, depth = [], [], 0
    for ch in s:
        if ch == '{':
            depth += 1
        elif ch == '}':
            depth -= 1
        if ch in ',|' and depth == 0:
            out.append(''.join(buf)); buf = []
        else:
            buf.append(ch)
    out.append(''.join(buf))
    return out


def expand_braces(p: str) -> list[str]:
    start = p.find('{')
    if start < 0:
        return [p]
    end = _find_brace(p, start)
    if end < 0:
        return [p]
    prefix, inner, suffix = p[:start], p[start + 1:end], p[end + 1:]
    out = []
    for alt in _split_top(inner):
        for tail in expand_braces(suffix):
            out.extend(expand_braces(prefix + alt + tail))
    return out


def route_matches(p: str, rs: set[str]) -> bool:
    if p in ALLOW:
        return True
    if p.endswith('*'):
        base = p.rstrip('*').rstrip('/')
        return any(r == base or r.startswith(base + '/') for r in rs)
    cands = expand_braces(p)
    for cand in cands:
        if cand.endswith('/'):
            cand = cand.rstrip('/')
        if any(re.fullmatch(re.sub(r'\{[^}]+\}', '[^/]+', r), cand) for r in rs):
            return True
        # parent-path shorthand, e.g. /api/analysis or /api/scheduler/trigger
        if any(r.startswith(cand + '/') for r in rs):
            return True
        # response-field suffix prose, e.g. /api/metrics.analytics
        if '.' in cand:
            base = cand.split('.', 1)[0]
            if any(re.fullmatch(re.sub(r'\{[^}]+\}', '[^/]+', r), base) for r in rs):
                return True
    return False


def check_api_paths() -> None:
    rs = routes()
    if len(rs) < 100:
        fail(f'doc gate: only parsed {len(rs)} routes; route parser likely broke')
    token_re = re.compile(r'(?<![A-Za-z0-9._-])/api/[A-Za-z0-9_.\-/{},*|]+')
    bad = {}
    for f in DOC_FILES:
        if not f.exists():
            continue
        for i, line in enumerate(f.read_text(encoding='utf-8').splitlines(), 1):
            for m in token_re.finditer(line):
                p = m.group(0).rstrip('.,;:)`')
                if not route_matches(p, rs):
                    bad.setdefault(p, []).append(f'{f.relative_to(ROOT)}:{i}')
    for p, at in sorted(bad.items()):
        fail(f'doc API path not registered: {p} ({", ".join(at[:4])})')


# ── Machine-derived counts ───────────────────────────────────────────
def check_counts() -> None:
    agents = (ROOT / 'AGENTS.md').read_text(encoding='utf-8')
    graph = json.loads((ROOT / 'free-harness-app/src/main/resources/graphs/stock-diagnosis.json')
                       .read_text(encoding='utf-8'))
    nodes = len(graph.get('nodes', []))
    if f'DAG（{nodes} 图节点' not in agents:
        fail(f'doc count: AGENTS.md DAG node count != graph source {nodes}')

    reg = (ROOT / 'free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/role/AnalystRegistry.java').read_text(encoding='utf-8')
    m = re.search(r'public static final List<Entry> ALL = List\.of\((.*?)\);\n', reg, re.S)
    roles = len(re.findall(r'^\s*e\(', m.group(1), re.M)) if m else -1
    if roles <= 0:
        fail('doc count: cannot derive AnalystRegistry.ALL count')
    else:
        dm = re.search(r'(\d+)\s*角色分析师', agents)
        if not dm:
            fail('doc count: AGENTS.md missing N 角色分析师 claim')
        elif int(dm.group(1)) != roles:
            fail(f'doc count: AGENTS.md says {dm.group(1)} 角色分析师, source has {roles}')

    reader = (ROOT / 'free-harness-market/src/main/java/com/jujin/harness/market/analytics/DuckDbAnalyticsReader.java').read_text(encoding='utf-8')
    ms = re.search(r'KNOWN_DATASETS = Set\.of\((.*?)\);', reader, re.S)
    read_datasets = set(re.findall(r'"([^"]+)"', ms.group(1))) if ms else set()
    if len(read_datasets) != 18:
        fail(f'doc count: DuckDbAnalyticsReader.KNOWN_DATASETS = {len(read_datasets)}, expected 18')
    py = ast.parse((ROOT / 'scripts/analytics_export.py').read_text(encoding='utf-8'))
    py_sets = {}
    for node in py.body:
        if isinstance(node, ast.Assign) and len(node.targets) == 1 and isinstance(node.targets[0], ast.Name):
            name = node.targets[0].id
            if name in ('DATASETS', 'OUTPUT_DATASETS'):
                try: py_sets[name] = ast.literal_eval(node.value)
                except Exception: pass
        if isinstance(node, ast.AnnAssign) and isinstance(node.target, ast.Name) and node.target.id == 'DATASETS':
            try: py_sets['DATASETS'] = ast.literal_eval(node.value)
            except Exception: pass
    total = len(py_sets.get('DATASETS', {})) + len(py_sets.get('OUTPUT_DATASETS', []))
    if total != 19:
        fail(f'doc count: Python analytics datasets = {total}, expected 19')
    if 'diagnosis_outcomes' in read_datasets:
        fail('doc count: diagnosis_outcomes must not be in DuckDbAnalyticsReader.KNOWN_DATASETS')
    if '分析层数据集 19 = 读取型 18' not in agents:
        fail('doc count: AGENTS.md dataset claim 19 = 18 + ledger not found')


# ── Version markers ─────────────────────────────────────────────────
def check_versions() -> None:
    tomls = sorted(ROOT.glob('free-harness-*/jeno.toml'))
    ver = None
    for f in tomls:
        m = re.search(r'(?m)^version\s*=\s*"([^"]+)"', f.read_text(encoding='utf-8'))
        if not m:
            fail(f'version: no top-level version in {f.relative_to(ROOT)}')
            continue
        if ver is None: ver = m.group(1)
        if m.group(1) != ver:
            fail(f'version: {f.relative_to(ROOT)} = {m.group(1)} != {ver}')
        for v in re.findall(r'vendor:([0-9]+\.[0-9]+\.[0-9]+)', f.read_text(encoding='utf-8')):
            if v != ver: fail(f'version: {f.relative_to(ROOT)} vendor dependency = {v} != {ver}')
    if ver is None: return
    pj = json.loads((ROOT / 'free-harness-frontend/package.json').read_text(encoding='utf-8'))
    lock = json.loads((ROOT / 'free-harness-frontend/package-lock.json').read_text(encoding='utf-8'))
    if pj.get('version') != ver: fail(f'version: frontend package.json={pj.get("version")} != {ver}')
    if lock.get('version') != ver: fail(f'version: package-lock version={lock.get("version")} != {ver}')
    if lock.get('packages', {}).get('', {}).get('version') != ver:
        fail(f'version: package-lock packages[""].version != {ver}')
    if f'## {ver} ' not in (ROOT / 'CHANGELOG.md').read_text(encoding='utf-8'):
        fail(f'version: CHANGELOG has no ## {ver} section')
    if f'free-harness-parent:{ver}' not in (ROOT / 'AGENTS.md').read_text(encoding='utf-8'):
        fail(f'version: AGENTS.md parent version != {ver}')


def main() -> int:
    check_api_paths()
    check_counts()
    check_versions()
    if failures:
        for f in failures: print('  ❌ ' + f)
        return 1
    print('  ✅ 文档 API 路径 / 机器派生计数 / 版本 marker 一致')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
