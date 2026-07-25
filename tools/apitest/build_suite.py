#!/usr/bin/env python3
"""Bundle the suite into one classic service-worker script.

An ES-module service worker ("type": "module") silently never started on this
build: no state published, no uploads, nothing in logcat. Rather than depend on
module-worker support, concatenate the sources into a single classic script so
there are no imports at all.

Output: suite.js  (referenced by manifest.json as the service worker)
"""
import os
import re

HERE = os.path.dirname(os.path.abspath(__file__))


def strip_exports(src):
    # `export const X` / `export function f` / `export class C` -> plain decls.
    src = re.sub(r'^export\s+(const|let|var|function|async\s+function|class)\b',
                 r'\1', src, flags=re.M)
    # Drop `export { ... }` blocks entirely.
    src = re.sub(r'^export\s*\{[^}]*\}\s*;?\s*$', '', src, flags=re.M)
    return src


def strip_imports(src):
    # Remove multi-line `import { ... } from '...';`
    return re.sub(r'^import\s+[\s\S]*?from\s+[\'"][^\'"]+[\'"]\s*;\s*$', '',
                  src, flags=re.M)


GLUE = r'''
// ---------------------------------------------------------------- worker glue
// The suite runs here, in the service worker, because every page-based host died
// mid-run: the action popup is dismissed by anything that changes the foreground
// activity, and a normal tab gets closed (by cleanup, by Android, or by a test),
// taking the run with it silently. A worker has neither.

const STATE_KEY = 'suiteState';
const REPORT_URL_MATCH = 'runner.html';
let running = false;

// The run lives in this worker, which has no UI. Without a dedicated report tab
// there is nothing left on screen when the run ends: the popup closes, and tab
// cleanup removes the scratch tabs, so the browser just sits on the home page.
// Open a report tab up front and focus it at the end so results stay visible.
async function openReportTab() {
  try {
    const existing = await chrome.tabs.query({});
    const found = existing.find((t) => (t.url || '').includes(REPORT_URL_MATCH));
    if (found) {
      await chrome.tabs.update(found.id, { active: true });
      return found.id;
    }
    const created = await chrome.tabs.create({
      url: chrome.runtime.getURL('runner.html?view=1'),
      active: true,
    });
    return created.id;
  } catch (e) {
    return -1;
  }
}

async function focusReportTab(tabId) {
  try {
    if (tabId >= 0) {
      await chrome.tabs.update(tabId, { active: true });
      return;
    }
    await openReportTab();
  } catch (e) {
    // Best effort only.
  }
}

async function publish(state) {
  try {
    await chrome.storage.local.set({ [STATE_KEY]: state });
  } catch (e) {
    // Never let reporting abort the run.
  }
}

async function runSuite() {
  if (running) return { alreadyRunning: true };
  running = true;
  let results = [];
  let lastUpload = 0;

  let swept = { closed: 0 };
  try {
    swept = await cleanupStaleTestTabs(-1);
  } catch (e) {
    // Sweeping is best effort.
  }
  // Windows first: at Chrome's 20-window cap, windows.create() hangs instead of
  // failing, so leftovers from earlier runs must go before any test runs.
  let sweptWindows = { closed: 0, total: -1, notes: [] };
  try {
    sweptWindows = await cleanupStaleTestWindows(-1);
  } catch (e) {
    sweptWindows.notes.push(String(e && e.message));
  }
  const reportTabId = await openReportTab();
  await publish({ phase: 'running', total: getTests().length, done: 0,
                  swept: swept.closed, sweptWindows, reportTabId, results: [] });

  try {
    results = await runAll({
      onProgress: async ({ index, total, group, name }) => {
        if (Date.now() - lastUpload > 2000) {
          lastUpload = Date.now();
          await upload('progress', results, { running: `${group} — ${name}` });
        }
        await publish({ phase: 'running', total, done: index,
                        current: `${group} — ${name}`, results });
      },
      onResult: async (row, all) => { results = all; },
    });
  } catch (e) {
    await publish({ phase: 'crashed', error: String(e && e.message), results });
  }

  let cleanup = {};
  try {
    cleanup = await cleanupTabs();
  } catch (e) {
    cleanup = { error: String(e && e.message) };
  }
  // Close windows the suite created. Left alone they accumulate across runs until
  // Android's app-instance limit is hit, at which point windows.create() stops
  // calling back and simply hangs.
  try {
    let keepWindowId = -1;
    if (reportTabId >= 0) {
      const rt = await chrome.tabs.get(reportTabId).catch(() => null);
      if (rt) keepWindowId = rt.windowId;
    }
    cleanup.windows = await cleanupWindows(keepWindowId);
  } catch (e) {
    cleanup.windows = { error: String(e && e.message) };
  }
  await publish({ phase: 'done', total: getTests().length, done: results.length,
                  results, cleanup, leaked: leakedResources() });
  await upload('final', results, { cleanup, leaked: leakedResources() });
  // Land the user on the results rather than on whatever tab happens to remain.
  await focusReportTab(reportTabId);
  running = false;
  return { finished: true, count: results.length };
}

chrome.runtime.onMessage.addListener((msg, sender, respond) => {
  if (msg === 'ping') { respond({ pong: true, ua: navigator.userAgent }); return true; }
  if (msg && msg.echo !== undefined) { respond({ echo: msg.echo }); return true; }
  if (msg === 'run-tests') {
    runSuite();               // not awaited: reply at once
    respond({ started: true });
    return true;
  }
  if (msg === 'suite-state') {
    chrome.storage.local.get(STATE_KEY).then((got) => respond(got[STATE_KEY] || null));
    return true;              // async respond
  }
  return false;
});

if (chrome.commands && chrome.commands.onCommand) {
  chrome.commands.onCommand.addListener((command) => {
    chrome.storage.local.set({ lastCommand: command });
  });
}
'''


def main():
    import glob
    import hashlib
    import json

    harness = strip_exports(open(os.path.join(HERE, 'harness.js')).read())
    tests = strip_imports(open(os.path.join(HERE, 'tests.js')).read())
    banner = ('// GENERATED by build_suite.py -- do not edit.\n'
              '// Sources: harness.js + tests.js + worker glue.\n\n')
    out = banner + harness + '\n' + tests + '\n' + GLUE

    leftover_export = [l for l in out.splitlines() if l.startswith('export ')]
    leftover_import = [l for l in out.splitlines() if l.startswith('import ')]
    assert not leftover_export, f'unstripped exports: {leftover_export[:3]}'
    assert not leftover_import, f'unstripped imports: {leftover_import[:3]}'

    # Content-addressed filename. A service worker's script is cached against its
    # URL, and manifest.json cannot carry a "?v=" query on service_worker, so
    # editing suite.js in place left the OLD worker running: results looked
    # unchanged and every fix appeared to fail. A new name per content hash forces
    # a fresh registration.
    digest = hashlib.md5(out.encode()).hexdigest()[:10]
    name = f'suite-{digest}.js'
    path = os.path.join(HERE, name)
    with open(path, 'w') as fh:
        fh.write(out)

    for stale in glob.glob(os.path.join(HERE, 'suite-*.js')) + \
                 glob.glob(os.path.join(HERE, 'suite.js')):
        if os.path.basename(stale) != name:
            os.remove(stale)

    mpath = os.path.join(HERE, 'manifest.json')
    manifest = json.load(open(mpath))
    manifest['background'] = {'service_worker': name}
    # Bump the version too, so the extension is unambiguously an update.
    parts = manifest.get('version', '1.0').split('.')
    parts[-1] = str(int(parts[-1]) + 1)
    manifest['version'] = '.'.join(parts)
    json.dump(manifest, open(mpath, 'w'), indent=2)

    print(f'wrote {name} ({len(out)} bytes), version {manifest["version"]}')
    print('no module syntax remains')
    print(name)


if __name__ == '__main__':
    main()
