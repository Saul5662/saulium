// Test harness for the Ultimatum/Android WebExtensions conformance suite.
//
// Hard-won constraints this harness is built around, all observed on-device:
//
//  * Closing the last tab tears down ChromeTabbedActivity and the whole browser
//    restarts. So cleanup NEVER takes the tab count below MIN_TABS, and only
//    ever removes tabs this suite created.
//  * Some calls never settle (tabs.detectLanguage was seen hanging forever).
//    Every call is time-boxed; a hang costs one test, not the run.
//  * Some calls take down the browser or renderer outright (windows.getAll
//    null-deref; negative window id tripping the response validator). Results
//    are therefore uploaded incrementally, so a crash still leaves a usable
//    report, and each test records its start before running so the crashing
//    test is identifiable from the last "started" marker.
//  * console.log does not reach logcat here, so progress is reported by upload.

export const CALL_TIMEOUT_MS = 5000;
export const EVENT_TIMEOUT_MS = 6000;
// Backstop for a whole test body, which may make several calls in sequence.
// It has to exceed a few CALL_TIMEOUT_MS in a row, or a test that is merely
// slow is recorded as a failure and looks like a regression. The per-call
// timeouts above are what normally catch a hang; this only bounds the rest.
export const TEST_TIMEOUT_MS = 30000;
// Deliberately conservative. Dropping to the last tab tears down
// ChromeTabbedActivity and the browser cold-starts, losing the run, so the
// suite keeps a comfortable margin rather than flirting with the limit.
export const MIN_TABS = 3;
export const UPLOAD_URL = 'http://localhost:8099/results';

const TIMED_OUT = Symbol('timed out');

export class AssertionError extends Error {}

export function assert(cond, msg) {
  if (!cond) throw new AssertionError(msg || 'assertion failed');
}

export function assertEq(actual, expected, what) {
  if (actual !== expected) {
    throw new AssertionError(`${what || 'value'}: expected ${JSON.stringify(expected)}, got ${JSON.stringify(actual)}`);
  }
}

export function assertType(value, type, what) {
  const actual = Array.isArray(value) ? 'array' : typeof value;
  if (actual !== type) {
    throw new AssertionError(`${what || 'value'}: expected type ${type}, got ${actual} (${JSON.stringify(value)?.slice(0, 60)})`);
  }
}

export function assertArray(value, what) {
  assert(Array.isArray(value), `${what || 'value'}: expected an array, got ${typeof value}`);
}

// Validates an object against {prop: 'type'} or {prop: fn(value)->bool}.
export function assertShape(obj, spec, what) {
  assert(obj && typeof obj === 'object', `${what}: expected an object, got ${typeof obj}`);
  for (const [key, want] of Object.entries(spec)) {
    const has = Object.prototype.hasOwnProperty.call(obj, key);
    assert(has, `${what}: missing property '${key}' (present: ${Object.keys(obj).join(',')})`);
    const value = obj[key];
    if (typeof want === 'function') {
      assert(want(value), `${what}.${key}: value ${JSON.stringify(value)} failed its predicate`);
    } else {
      const actual = Array.isArray(value) ? 'array' : typeof value;
      assert(actual === want, `${what}.${key}: expected ${want}, got ${actual}`);
    }
  }
}

export function withTimeout(promise, ms = CALL_TIMEOUT_MS) {
  return Promise.race([
    Promise.resolve(promise),
    new Promise((res) => setTimeout(() => res(TIMED_OUT), ms)),
  ]).then((r) => {
    if (r === TIMED_OUT) {
      throw new AssertionError(`call never settled within ${ms}ms (no resolve, no reject)`);
    }
    return r;
  });
}

// Asserts a call rejects, optionally that the message contains `substr`.
export async function assertRejects(fn, substr, what) {
  let resolved;
  try {
    resolved = await withTimeout(Promise.resolve().then(fn));
  } catch (e) {
    // Only a rejection from the call under test counts. An AssertionError comes
    // from this harness (a timeout, or an assert inside `fn`), and treating one
    // as "it rejected" would turn a failed assertion into a pass.
    if (e instanceof AssertionError) throw e;
    const msg = e && e.message ? e.message : String(e);
    if (substr && !msg.toLowerCase().includes(substr.toLowerCase())) {
      throw new AssertionError(`${what || 'call'}: rejected but message ${JSON.stringify(msg)} lacks ${JSON.stringify(substr)}`);
    }
    return msg;
  }
  throw new AssertionError(`${what || 'call'}: expected rejection, but it resolved with ${JSON.stringify(resolved)?.slice(0, 80)}`);
}

// Waits for an extension event, or throws on timeout.
export function waitForEvent(event, { filter, timeout = EVENT_TIMEOUT_MS, name } = {}) {
  return new Promise((resolve, reject) => {
    let done = false;
    const listener = (...args) => {
      if (done) return;
      if (filter && !filter(...args)) return;
      done = true;
      try { event.removeListener(listener); } catch { /* best effort */ }
      resolve(args);
    };
    event.addListener(listener);
    setTimeout(() => {
      if (done) return;
      done = true;
      try { event.removeListener(listener); } catch { /* best effort */ }
      reject(new AssertionError(`event ${name || ''} did not fire within ${timeout}ms`));
    }, timeout);
  });
}

export const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// ---------------------------------------------------------------- registry

const tests = [];

/**
 * @param group  logical grouping, e.g. 'tabs.query'
 * @param name   unique test name
 * @param expect 'pass' for behaviour that must work, or 'known-gap' for an
 *               unimplemented API, so a gap that starts working is reported as
 *               FIXED rather than silently ignored.
 * @param fn     async test body; throw to fail.
 */
export function test(group, name, expect, fn) {
  assert(expect === 'pass' || expect === 'known-gap', `bad expect: ${expect}`);
  tests.push({ group, name, expect, fn });
}

export function getTests() {
  return tests;
}

// ------------------------------------------------------------ tab bookkeeping

const createdTabs = new Set();
const createdWindows = new Set();

export function trackTab(id) {
  if (typeof id === 'number' && id >= 0) createdTabs.add(id);
  return id;
}
export function trackWindow(id) {
  if (typeof id === 'number' && id >= 0) createdWindows.add(id);
  return id;
}
export function untrackTab(id) {
  createdTabs.delete(id);
}

// Every tab a test opens is closed as soon as that test finishes. Accumulating
// them cost a whole run once (~25 tabs meant ~25 renderers and Android's lmkd
// killed the browser mid-suite), and it also buries the suite's own report under
// a pile of tabs. Zero means "leave none of ours behind".
export const MAX_LIVE_TRACKED_TABS = 0;

export async function trimTabs() {
  while (createdTabs.size > MAX_LIVE_TRACKED_TABS) {
    let all;
    try {
      all = await withTimeout(chrome.tabs.query({}));
    } catch {
      return;
    }
    if (all.length <= MIN_TABS + 1) return;  // never approach the last tab
    const id = createdTabs.values().next().value;
    createdTabs.delete(id);
    try {
      await withTimeout(chrome.tabs.remove(id));
    } catch {
      // Already gone, or removal refused; either way stop tracking it.
    }
  }
}

// Removes only tabs this suite created, and never drops below MIN_TABS.
export async function cleanupTabs(log) {
  const notes = [];
  for (const id of [...createdTabs]) {
    let all = [];
    try {
      all = await withTimeout(chrome.tabs.query({}));
    } catch (e) {
      notes.push(`query failed during cleanup: ${e.message}`);
      break;
    }
    if (all.length <= MIN_TABS) {
      notes.push(`stopped at ${all.length} tab(s): keeping MIN_TABS=${MIN_TABS} open so the activity survives`);
      break;
    }
    try {
      await withTimeout(chrome.tabs.remove(id));
      createdTabs.delete(id);
    } catch (e) {
      notes.push(`tabs.remove(${id}) failed: ${e.message}`);
      createdTabs.delete(id);
    }
  }
  if (log && notes.length) notes.forEach(log);
  return { remainingTracked: createdTabs.size, notes };
}

export function leakedResources() {
  return { tabs: [...createdTabs], windows: [...createdWindows] };
}

// Sweeps windows left by earlier runs. This has to happen at START of a run, not
// only at the end: Chrome allows at most 20 windows, and once that cap is reached
// chrome.windows.create() never calls back at all — it just hangs. Because it
// hangs, trackWindow() never records the window, so end-of-run cleanup cannot see
// it either. The leak is therefore self-perpetuating and only a startup sweep
// breaks it. Only closes windows whose tabs are all pages this suite opens.
export const CHROME_MAX_WINDOWS = 20;

export async function cleanupStaleTestWindows(keepWindowId) {
  const OURS = [/^about:blank$/, /^http:\/\/localhost:8099\//];
  const notes = [];
  let closed = 0;
  let wins;
  try {
    wins = await withTimeout(chrome.windows.getAll({ populate: true }), 5000);
  } catch (e) {
    return { closed, total: -1, notes: [`windows.getAll failed: ${e.message}`] };
  }
  const total = wins.length;
  for (const w of wins) {
    if (w.id === keepWindowId) continue;
    if (wins.length - closed <= 1) break;           // never close the last window
    const tabs = w.tabs || [];
    const isOurs = tabs.length > 0 && tabs.every((t) => {
      const url = t.url || t.pendingUrl || '';
      if (url.startsWith('chrome-extension://')) return false;  // report page
      return OURS.some((re) => re.test(url));
    });
    if (!isOurs) continue;
    try {
      await withTimeout(chrome.windows.remove(w.id), 4000);
      closed++;
    } catch (e) {
      notes.push(`windows.remove(${w.id}) failed: ${e.message}`);
    }
  }
  if (total >= CHROME_MAX_WINDOWS) {
    notes.push(`started at ${total} windows, at or above Chrome's ${CHROME_MAX_WINDOWS}-window cap`);
  }
  return { closed, total, notes };
}

// Windows the suite created are closed at the end of the run as well. Never
// closes the window hosting `keepWindowId` (the report page).
export async function cleanupWindows(keepWindowId) {
  const notes = [];
  for (const id of [...createdWindows]) {
    createdWindows.delete(id);
    if (id === keepWindowId) {
      notes.push(`kept window ${id} (hosts the report page)`);
      continue;
    }
    try {
      await withTimeout(chrome.windows.remove(id), 4000);
    } catch (e) {
      notes.push(`windows.remove(${id}) failed: ${e.message}`);
    }
  }
  return { notes };
}

// Closes leftovers from earlier runs. Tabs created by a run that crashed are not
// in createdTabs, so without this the profile accumulates them across runs (the
// "30 tabs" problem). Only touches tabs whose URL is one this suite opens, never
// the page running the suite, and never goes below MIN_TABS.
export async function cleanupStaleTestTabs(selfTabId) {
  const OURS = [/^about:blank$/, /^http:\/\/localhost:8099\//];
  let closed = 0;
  let all;
  try {
    all = await withTimeout(chrome.tabs.query({}));
  } catch {
    return { closed, note: 'query failed' };
  }
  const candidates = all.filter((t) => {
    if (t.id === selfTabId) return false;
    const url = t.url || t.pendingUrl || '';
    if (url.startsWith('chrome-extension://')) return false;  // the runner page
    return OURS.some((re) => re.test(url));
  });
  for (const t of candidates) {
    if (all.length - closed <= MIN_TABS) break;
    try {
      await withTimeout(chrome.tabs.remove(t.id));
      closed++;
    } catch {
      // Nothing to do; move on.
    }
  }
  return { closed, examined: all.length };
}

// ------------------------------------------------------------------- runner

export async function runAll({ onResult, onProgress } = {}) {
  const results = [];
  for (let i = 0; i < tests.length; i++) {
    const t = tests[i];
    const started = Date.now();
    // Record the attempt before running it: if this test crashes the process,
    // the last 'started' row in the uploaded report names the culprit.
    if (onProgress) await onProgress({ index: i, total: tests.length, group: t.group, name: t.name });

    let row;
    // An absent namespace is reported as SKIP, not as a failure: without this
    // every test of a missing API counts as a REGRESSION, which buries the real
    // regressions when comparing two browser versions. 'namespaces' is exempt
    // because that group exists precisely to assert which APIs are present.
    const ns = t.group.split('.')[0];
    if (ns !== 'namespaces' && !chrome[ns]) {
      row = { ...meta(t), status: 'skip', detail: `chrome.${ns} namespace absent` };
    } else {
      try {
        const detail = await withTimeout(Promise.resolve().then(t.fn), TEST_TIMEOUT_MS);
        row = { ...meta(t), status: 'pass', detail: typeof detail === 'string' ? detail : 'ok' };
      } catch (e) {
        row = { ...meta(t), status: 'fail', detail: (e && e.message ? e.message : String(e)).slice(0, 300) };
      }
    }
    row.ms = Date.now() - started;
    row.outcome = classify(row);
    // Keep memory flat so lmkd does not kill the browser part-way through.
    await trimTabs();
    // Record the tab count after each test. When a run dies without any crash
    // signature, this is what shows which test drained the tabs.
    try {
      const open = await withTimeout(chrome.tabs.query({}), 2000);
      row.tabsAfter = open.length;
      row.trackedAfter = createdTabs.size;
    } catch {
      row.tabsAfter = -1;
    }
    results.push(row);
    if (onResult) await onResult(row, results);
  }
  return results;
}

function meta(t) {
  return { group: t.group, name: t.name, expect: t.expect };
}

// PASS / REGRESSION / KNOWN-GAP / FIXED — the distinction that makes the
// ground-truth expectations useful rather than decorative.
function classify(row) {
  if (row.status === 'skip') return 'SKIP';
  if (row.expect === 'pass') return row.status === 'pass' ? 'PASS' : 'REGRESSION';
  return row.status === 'pass' ? 'FIXED' : 'KNOWN-GAP';
}

export async function upload(tag, results, extra = {}) {
  const counts = results.reduce((acc, r) => {
    acc[r.outcome] = (acc[r.outcome] || 0) + 1;
    return acc;
  }, {});
  try {
    const res = await fetch(UPLOAD_URL, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        suite: 'ultimatum-webext-api',
        tag,
        counts,
        total: results.length,
        results,
        ...extra,
      }, null, 1),
    });
    return res.ok;
  } catch {
    return false;
  }
}
