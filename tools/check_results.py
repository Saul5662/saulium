#!/usr/bin/env python3
"""Turns an uploaded test-suite report into a verdict.

Exit status:
  0  no regressions
  1  at least one REGRESSION (something that used to work is broken)
  2  no usable report found (suite never uploaded -> it probably took the
     browser down; the last 'running' field names the likely culprit)
"""
import json
import os
import sys
from collections import Counter, defaultdict

HERE = os.path.dirname(os.path.abspath(__file__))
ORDER = ['REGRESSION', 'FIXED', 'KNOWN-GAP', 'SKIP', 'PASS']


def load(path):
    with open(path) as fh:
        return json.load(fh)


def main():
    path = sys.argv[1] if len(sys.argv) > 1 else os.path.join(HERE, 'results.json')
    if not os.path.exists(path):
        print(f'no report at {path}', file=sys.stderr)
        return 2

    d = load(path)
    rows = d.get('results') or []
    if not rows:
        print('report contains no results', file=sys.stderr)
        return 2

    counts = Counter(r['outcome'] for r in rows)
    tag = d.get('tag')
    total_declared = d.get('total', len(rows))

    print(f"report tag={tag}  rows={len(rows)}  declared_total={total_declared}")
    print('  ' + '  '.join(f'{o}={counts.get(o, 0)}' for o in ORDER))

    if tag != 'final':
        running = d.get('running')
        print()
        print('INCOMPLETE REPORT — the suite did not reach its final upload.')
        if running:
            print(f'  last test started: {running}')
            print('  that test is the likely cause of a browser/renderer crash.')

    by_outcome = defaultdict(list)
    for r in rows:
        by_outcome[r['outcome']].append(r)

    for outcome in ('REGRESSION', 'FIXED', 'KNOWN-GAP'):
        if not by_outcome[outcome]:
            continue
        print(f'\n=== {outcome} ({len(by_outcome[outcome])}) ===')
        for r in by_outcome[outcome]:
            print(f'  {r["group"]:26s} {r["name"][:58]:60s} {r["detail"][:90]}')

    slow = sorted((r for r in rows if r.get('ms', 0) > 3000), key=lambda r: -r['ms'])
    if slow:
        print(f'\n=== SLOW (>3s), possible hangs ({len(slow)}) ===')
        for r in slow[:10]:
            print(f'  {r["ms"]:6d}ms  {r["group"]} — {r["name"][:60]}')

    cleanup = d.get('cleanup') or {}
    leaked = d.get('leaked') or {}
    if cleanup.get('notes'):
        print('\ncleanup notes:')
        for n in cleanup['notes']:
            print(f'  - {n}')
    if leaked.get('tabs') or leaked.get('windows'):
        print(f"\nleaked: {len(leaked.get('tabs', []))} tab(s), "
              f"{len(leaked.get('windows', []))} window(s) left open "
              f"(closing the last tab would kill the activity)")

    regressions = len(by_outcome['REGRESSION'])
    print()
    if regressions:
        print(f'VERDICT: FAIL — {regressions} regression(s)')
        return 1
    if tag != 'final':
        print('VERDICT: INCOMPLETE — no regressions among tests that ran, but the suite did not finish')
        return 1
    print(f"VERDICT: PASS — {counts.get('PASS', 0)} passing, "
          f"{counts.get('KNOWN-GAP', 0)} known gap(s), {counts.get('FIXED', 0)} newly fixed")
    return 0


if __name__ == '__main__':
    sys.exit(main())
