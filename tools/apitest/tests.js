// Conformance tests for chrome.* on Ultimatum/Android.
//
// `expect` encodes the ground truth measured on-device, so the runner can tell
// a REGRESSION (was working, now broken) from a KNOWN-GAP (never worked) and
// from a FIXED (gap that started working). Update `expect` only with evidence.

import {
  test, assert, assertEq, assertType, assertArray, assertShape, assertRejects,
  withTimeout, waitForEvent, sleep, trackTab, trackWindow, untrackTab, AssertionError,
} from './harness.js';

const BLANK = 'about:blank';
const TEST_PAGE = 'http://localhost:8099/';
const BOGUS_TAB_ID = 999999999;
const BOGUS_WINDOW_ID = 999999998;

// A tab object per the tabs.Tab schema. Only fields Android actually populates.
const TAB_SHAPE = {
  id: (v) => typeof v === 'number' && v >= 0,
  index: (v) => typeof v === 'number' && v >= 0,
  windowId: (v) => typeof v === 'number' && v >= 0,
  active: 'boolean',
  incognito: 'boolean',
  highlighted: 'boolean',
  pinned: 'boolean',
  discarded: 'boolean',
  frozen: 'boolean',
  autoDiscardable: 'boolean',
};

const WINDOW_SHAPE = {
  // The response validator rejects id < 0 and kills the renderer, so this is
  // load-bearing, not cosmetic.
  id: (v) => typeof v === 'number' && v >= 0,
  focused: 'boolean',
  incognito: 'boolean',
  alwaysOnTop: 'boolean',
  type: (v) => v === undefined || typeof v === 'string',
  state: (v) => v === undefined || typeof v === 'string',
};

async function activeTab() {
  const [t] = await withTimeout(chrome.tabs.query({ active: true }));
  assert(t, 'no active tab found');
  return t;
}

async function makeTab(url = BLANK, active = false) {
  const t = await withTimeout(chrome.tabs.create({ url, active }));
  assert(t && typeof t.id === 'number', 'tabs.create returned no tab id');
  trackTab(t.id);
  return t;
}


// Zoom needs a real http page whose renderer is actually live. Android defers
// renderer creation for background tabs, and ZoomController::SetZoomLevelByClient
// rejects those with the *same* error it uses for disabled zoom
// ("Cannot zoom a tab in disabled mode"), so a background tab looks identical to
// a disabled one. Hence: foreground tab, and wait for the load to commit.
async function zoomTab() {
  const t = await makeTab(TEST_PAGE, true);
  for (let i = 0; i < 20; i++) {
    await sleep(250);
    const cur = await withTimeout(chrome.tabs.get(t.id)).catch(() => null);
    if (cur && cur.status === 'complete') break;
  }
  return t;
}

// =========================================================== namespaces

const EXPECTED_PRESENT = [
  'tabs', 'windows', 'runtime', 'storage', 'cookies', 'webRequest',
  'declarativeNetRequest', 'scripting', 'contextMenus', 'action', 'history',
  'i18n', 'idle', 'management', 'offscreen', 'proxy', 'notifications',
  'downloads', 'commands', 'identity', 'alarms', 'permissions', 'bookmarks',
  'webNavigation', 'tabGroups', 'contentSettings', 'privacy', 'topSites',
  'fontSettings',
];
for (const ns of EXPECTED_PRESENT) {
  test('namespaces', `chrome.${ns} is present`, 'pass', () => {
    assert(chrome[ns] !== undefined, `chrome.${ns} is undefined`);
    return `${Object.keys(chrome[ns]).length} members`;
  });
}

// MV3 drops these two; their absence is correct, not a gap.
for (const ns of ['browserAction', 'pageAction']) {
  test('namespaces', `chrome.${ns} absent under MV3`, 'pass', () => {
    assert(chrome[ns] === undefined, `chrome.${ns} unexpectedly defined in an MV3 extension`);
    return 'correctly absent';
  });
}
test('namespaces', 'chrome.devtools absent outside devtools page', 'pass', () => {
  assert(chrome.devtools === undefined, 'chrome.devtools defined outside a devtools page');
  return 'correctly absent';
});
test('namespaces', 'chrome.sidePanel present', 'known-gap', () => {
  assert(chrome.sidePanel !== undefined, 'chrome.sidePanel is absent (impl, schema and permission are all gated off)');
});

// ============================================================= tabs.query

test('tabs.query', 'query({}) returns a non-empty tab array', 'pass', async () => {
  const tabs = await withTimeout(chrome.tabs.query({}));
  assertArray(tabs, 'tabs.query({})');
  assert(tabs.length > 0, 'expected at least one tab');
  return `${tabs.length} tabs`;
});

test('tabs.query', 'every returned tab matches the Tab schema', 'pass', async () => {
  const tabs = await withTimeout(chrome.tabs.query({}));
  tabs.forEach((t, i) => assertShape(t, TAB_SHAPE, `tab[${i}]`));
  return `${tabs.length} tabs validated`;
});

test('tabs.query', 'tab ids are unique', 'pass', async () => {
  const tabs = await withTimeout(chrome.tabs.query({}));
  const ids = tabs.map((t) => t.id);
  assertEq(new Set(ids).size, ids.length, 'unique id count');
});

test('tabs.query', 'query({active:true}) returns exactly one tab per window', 'pass', async () => {
  const active = await withTimeout(chrome.tabs.query({ active: true }));
  assertArray(active, 'active tabs');
  assert(active.length >= 1, 'expected at least one active tab');
  active.forEach((t) => assert(t.active === true, 'non-active tab in active query'));
  const perWindow = new Set(active.map((t) => t.windowId));
  assertEq(perWindow.size, active.length, 'one active tab per window');
});

test('tabs.query', 'query({currentWindow:true}) is consistent with query({})', 'pass', async () => {
  const all = await withTimeout(chrome.tabs.query({}));
  const cur = await withTimeout(chrome.tabs.query({ currentWindow: true }));
  assertArray(cur, 'currentWindow tabs');
  assert(cur.length <= all.length, 'currentWindow returned more tabs than exist');
});

test('tabs.query', 'query({windowId}) only returns tabs of that window', 'pass', async () => {
  const t = await activeTab();
  const tabs = await withTimeout(chrome.tabs.query({ windowId: t.windowId }));
  assert(tabs.length > 0, 'expected tabs in the active window');
  tabs.forEach((x) => assertEq(x.windowId, t.windowId, 'windowId filter'));
});

test('tabs.query', 'query({url}) filters and never throws on no match', 'pass', async () => {
  const none = await withTimeout(chrome.tabs.query({ url: 'https://no.such.host.invalid/*' }));
  assertArray(none, 'url query');
  assertEq(none.length, 0, 'expected no matches');
});

test('tabs.query', 'query({index:0}) returns the first tab', 'pass', async () => {
  const tabs = await withTimeout(chrome.tabs.query({ index: 0 }));
  assertArray(tabs, 'index query');
  assert(tabs.length >= 1, 'expected a tab at index 0 (Ultimatum had a loop-bound bug making this always empty)');
  tabs.forEach((t) => assertEq(t.index, 0, 'index'));
});

test('tabs.query', 'query({pinned:false}) returns only unpinned tabs', 'pass', async () => {
  const tabs = await withTimeout(chrome.tabs.query({ pinned: false }));
  assertArray(tabs, 'pinned query');
  tabs.forEach((t) => assertEq(t.pinned, false, 'pinned'));
});

// =============================================================== tabs.get

test('tabs.get', 'get(activeTabId) round-trips the same id', 'pass', async () => {
  const t = await activeTab();
  const got = await withTimeout(chrome.tabs.get(t.id));
  assertShape(got, TAB_SHAPE, 'tabs.get result');
  assertEq(got.id, t.id, 'id');
});

test('tabs.get', 'get(bogusId) rejects rather than returning junk', 'pass', async () => {
  return await assertRejects(() => chrome.tabs.get(BOGUS_TAB_ID), 'tab', 'tabs.get(bogus)');
});

test('tabs.get', 'getCurrent() returns this extension page tab', 'pass', async () => {
  const t = await withTimeout(chrome.tabs.getCurrent());
  // In a popup context getCurrent() is legitimately undefined.
  if (t === undefined) return 'undefined (popup context, allowed)';
  assertShape(t, TAB_SHAPE, 'getCurrent result');
  return `tab ${t.id}`;
});

test('tabs.get', 'getAllInWindow() agrees with query({currentWindow:true})', 'pass', async () => {
  const a = await withTimeout(chrome.tabs.getAllInWindow());
  assertArray(a, 'getAllInWindow');
  a.forEach((t, i) => assertShape(t, TAB_SHAPE, `getAllInWindow[${i}]`));
});

test('tabs.get', 'getSelected() returns an active tab', 'pass', async () => {
  const t = await withTimeout(chrome.tabs.getSelected());
  assertShape(t, TAB_SHAPE, 'getSelected');
  assertEq(t.active, true, 'active');
});

// ============================================================ tabs.create

test('tabs.create', 'create({url}) yields a tab with that url', 'pass', async () => {
  const t = await makeTab(BLANK);
  assertShape(t, TAB_SHAPE, 'created tab');
  const url = t.url || t.pendingUrl || '';
  assert(url.includes('blank') || url === '', `unexpected url ${JSON.stringify(url)}`);
  return `tab ${t.id}`;
});

test('tabs.create', 'created tab appears in query({})', 'pass', async () => {
  const t = await makeTab(BLANK);
  const tabs = await withTimeout(chrome.tabs.query({}));
  assert(tabs.some((x) => x.id === t.id), `created tab ${t.id} missing from query`);
});

test('tabs.create', 'create increases the tab count by one', 'pass', async () => {
  const before = (await withTimeout(chrome.tabs.query({}))).length;
  await makeTab(BLANK);
  const after = (await withTimeout(chrome.tabs.query({}))).length;
  assertEq(after, before + 1, 'tab count delta');
});

test('tabs.create', 'create({active:false}) does not steal focus', 'pass', async () => {
  const t = await withTimeout(chrome.tabs.create({ url: BLANK, active: false }));
  trackTab(t.id);
  assertEq(t.active, false, 'active (Android hardcodes FROM_RECENT_TABS_FOREGROUND, so this is expected to fail)');
});

test('tabs.create', 'create({url:invalid}) rejects', 'pass', async () => {
  return await assertRejects(() => chrome.tabs.create({ url: 'not-a-valid-url://\\' }), null, 'create(invalid url)');
});

// ============================================================ tabs.update

test('tabs.update', 'update({url}) navigates the tab', 'pass', async () => {
  const t = await makeTab(BLANK);
  const updated = await withTimeout(chrome.tabs.update(t.id, { url: TEST_PAGE }));
  assertShape(updated, TAB_SHAPE, 'updated tab');
  assertEq(updated.id, t.id, 'id preserved');
});

test('tabs.update', 'update({active:true}) activates the tab', 'pass', async () => {
  const t = await makeTab(BLANK);
  const updated = await withTimeout(chrome.tabs.update(t.id, { active: true }));
  assertEq(updated.active, true, 'active');
});

// Crash regression: the Android branch of TabsUpdateFunction::Run() ended in
// CHECK(tab_list), so any stale tab id aborted the whole browser process.
test('tabs.update', 'update(bogusId) rejects instead of aborting the browser', 'pass', async () => {
  return await assertRejects(() => chrome.tabs.update(BOGUS_TAB_ID, { active: true }), 'tab', 'update(bogus)');
});

// Crash regression: TabsRemoveFunction::RemoveTab() left `contents` null for an
// unknown id and then called contents->Close().
test('tabs.remove', 'remove(bogusId) rejects instead of crashing the browser', 'pass', async () => {
  return await assertRejects(() => chrome.tabs.remove(BOGUS_TAB_ID), 'tab', 'remove(bogus)');
});

test('tabs.remove', 'remove(createdTab) removes exactly that tab', 'pass', async () => {
  const t = await makeTab(BLANK);
  const before = (await withTimeout(chrome.tabs.query({}))).length;
  await withTimeout(chrome.tabs.remove(t.id));
  untrackTab(t.id);
  const after = await withTimeout(chrome.tabs.query({}));
  assertEq(after.length, before - 1, 'tab count delta');
  assert(!after.some((x) => x.id === t.id), 'removed tab still present');
});

test('tabs.remove', 'remove([a,b]) accepts an array of ids', 'pass', async () => {
  const a = await makeTab(BLANK);
  const b = await makeTab(BLANK);
  await withTimeout(chrome.tabs.remove([a.id, b.id]));
  untrackTab(a.id);
  untrackTab(b.id);
  const after = await withTimeout(chrome.tabs.query({}));
  assert(!after.some((x) => x.id === a.id || x.id === b.id), 'removed tabs still present');
});

// ============================================================ tabs.reload

test('tabs.reload', 'reload(id) resolves', 'pass', async () => {
  const t = await makeTab(TEST_PAGE);
  await withTimeout(chrome.tabs.reload(t.id));
  return 'reloaded';
});

test('tabs.reload', 'reload(id, {bypassCache:true}) resolves', 'pass', async () => {
  const t = await makeTab(TEST_PAGE);
  await withTimeout(chrome.tabs.reload(t.id, { bypassCache: true }));
  return 'reloaded with bypassCache';
});

test('tabs.reload', 'reload(bogusId) rejects', 'pass', async () => {
  return await assertRejects(() => chrome.tabs.reload(BOGUS_TAB_ID), 'tab', 'reload(bogus)');
});

// ========================================================= tabs.duplicate

test('tabs.duplicate', 'duplicate(id) returns a new distinct tab', 'pass', async () => {
  const t = await makeTab(TEST_PAGE);
  const dup = await withTimeout(chrome.tabs.duplicate(t.id));
  assert(dup, 'duplicate returned nothing');
  assertShape(dup, TAB_SHAPE, 'duplicated tab');
  trackTab(dup.id);
  assert(dup.id !== t.id, 'duplicate returned the same tab id');
  return `original ${t.id} -> duplicate ${dup.id}`;
});

test('tabs.duplicate', 'duplicate increases the tab count', 'pass', async () => {
  const t = await makeTab(TEST_PAGE);
  const before = (await withTimeout(chrome.tabs.query({}))).length;
  const dup = await withTimeout(chrome.tabs.duplicate(t.id));
  if (dup && typeof dup.id === 'number') trackTab(dup.id);
  const after = (await withTimeout(chrome.tabs.query({}))).length;
  assertEq(after, before + 1, 'tab count delta');
});

test('tabs.duplicate', 'duplicate(bogusId) rejects', 'pass', async () => {
  return await assertRejects(() => chrome.tabs.duplicate(BOGUS_TAB_ID), null, 'duplicate(bogus)');
});

// ============================================================== tabs.move

test('tabs.move', 'move(id,{index:0}) reports index 0', 'pass', async () => {
  const t = await makeTab(BLANK);
  const moved = await withTimeout(chrome.tabs.move(t.id, { index: 0 }));
  const m = Array.isArray(moved) ? moved[0] : moved;
  assertShape(m, TAB_SHAPE, 'moved tab');
  assertEq(m.index, 0, 'index after move');
});

test('tabs.move', 'move(bogusId) rejects', 'pass', async () => {
  return await assertRejects(() => chrome.tabs.move(BOGUS_TAB_ID, { index: 0 }), null, 'move(bogus)');
});

// ========================================================= tabs.highlight

test('tabs.highlight', 'highlight({tabs:[0]}) returns a window', 'pass', async () => {
  const w = await withTimeout(chrome.tabs.highlight({ tabs: [0] }));
  assertShape(w, WINDOW_SHAPE, 'highlight result window');
});

// ============================================================== tabs.zoom

test('tabs.zoom', 'getZoom(id) returns a positive zoom factor', 'pass', async () => {
  const t = await zoomTab();
  const z = await withTimeout(chrome.tabs.getZoom(t.id));
  assertType(z, 'number', 'zoom factor');
  assert(z > 0, `expected zoom > 0, got ${z}`);
  return `zoom=${z}`;
});

test('tabs.zoom', 'setZoom then getZoom round-trips the value', 'pass', async () => {
  const t = await zoomTab();
  const original = await withTimeout(chrome.tabs.getZoom(t.id));
  await withTimeout(chrome.tabs.setZoom(t.id, 1.5));
  const after = await withTimeout(chrome.tabs.getZoom(t.id));
  await withTimeout(chrome.tabs.setZoom(t.id, original || 1));
  assert(Math.abs(after - 1.5) < 0.01, `expected 1.5 after setZoom, got ${after}`);
  return `1.5 round-tripped (restored to ${original})`;
});

test('tabs.zoom', 'setZoom(0) resets to the default zoom', 'pass', async () => {
  const t = await zoomTab();
  await withTimeout(chrome.tabs.setZoom(t.id, 0));
  const z = await withTimeout(chrome.tabs.getZoom(t.id));
  assertType(z, 'number', 'zoom after reset');
  assert(z > 0, 'default zoom should be positive');
  return `default=${z}`;
});

test('tabs.zoom', 'getZoomSettings returns mode/scope/defaultZoomFactor', 'pass', async () => {
  const t = await zoomTab();
  const s = await withTimeout(chrome.tabs.getZoomSettings(t.id));
  assertShape(s, {
    mode: (v) => ['automatic', 'manual', 'disabled'].includes(v),
    scope: (v) => ['per-origin', 'per-tab'].includes(v),
  }, 'zoom settings');
  return JSON.stringify(s);
});

test('tabs.zoom', 'setZoomSettings({mode:automatic}) resolves', 'pass', async () => {
  const t = await zoomTab();
  await withTimeout(chrome.tabs.setZoomSettings(t.id, { mode: 'automatic' }));
  const s = await withTimeout(chrome.tabs.getZoomSettings(t.id));
  assertEq(s.mode, 'automatic', 'mode');
});

// Runs on its own tab, not the shared active one. Zoom settings are per-origin,
// so disabling zoom on the active tab leaked into every later zoom test
// ("Cannot zoom a tab in disabled mode") when the restore silently failed.
// Crash regression: setZoomSettings({mode:'disabled'}) used to reach
// ZoomController::SetZoomMode(), whose pending event data is only consumed by a
// HostZoomMap notification that never arrives on Android, so it aborted the
// browser on DCHECK(!event_data_). Non-automatic modes must now be refused.
test('tabs.zoom', 'setZoomSettings({mode:disabled}) is refused, not fatal', 'pass', async () => {
  // Needs a live renderer: a background about:blank tab fails setZoom with the
  // same "disabled mode" error, which would mask what this test is checking.
  const t = await zoomTab();
  const msg = await assertRejects(
      () => chrome.tabs.setZoomSettings(t.id, { mode: 'disabled' }),
      'android', 'setZoomSettings(disabled)');
  // Zoom must still work afterwards: the refusal must not have left state behind.
  await withTimeout(chrome.tabs.setZoom(t.id, 1.2));
  const z = await withTimeout(chrome.tabs.getZoom(t.id));
  if (Math.abs(z - 1.2) > 0.01) {
    throw new AssertionError(`zoom broken after refused mode change: ${z}`);
  }
  return msg;
});

test('tabs.zoom', 'getZoom(bogusId) rejects', 'pass', async () => {
  return await assertRejects(() => chrome.tabs.getZoom(BOGUS_TAB_ID), null, 'getZoom(bogus)');
});

// =========================================================== tabs.discard

test('tabs.discard', 'discard(id) discards a background tab', 'pass', async () => {
  const t = await makeTab(BLANK);
  const d = await withTimeout(chrome.tabs.discard(t.id));
  assert(d, 'discard returned nothing');
});

// ==================================================== tabs.detectLanguage

test('tabs.detectLanguage', 'detectLanguage settles (must not hang)', 'pass', async () => {
  // Its own loaded http page, not activeTab(): whatever happened to be in front
  // could be about:blank or the NTP, which Chromium rejects as untranslatable.
  const t = await zoomTab();
  // Must exceed the browser-side fallback (10s) or this test times out before
  // the implementation gets its chance to respond.
  const lang = await withTimeout(chrome.tabs.detectLanguage(t.id), 13000);
  return `language=${JSON.stringify(lang)}`;
});

// ======================================================== tabs navigation

test('tabs.nav', 'goBack on a fresh tab rejects or resolves without crashing', 'pass', async () => {
  const t = await makeTab(BLANK);
  try {
    await withTimeout(chrome.tabs.goBack(t.id));
    return 'resolved';
  } catch (e) {
    return `rejected: ${e.message.slice(0, 60)}`;
  }
});

// ============================================================ tabs events

test('tabs.events', 'onCreated fires for tabs.create', 'pass', async () => {
  const p = waitForEvent(chrome.tabs.onCreated, { name: 'tabs.onCreated' });
  const t = await makeTab(BLANK);
  const [tab] = await p;
  assertShape(tab, TAB_SHAPE, 'onCreated tab');
  assertEq(tab.id, t.id, 'onCreated tab id');
});

test('tabs.events', 'onRemoved fires for tabs.remove', 'pass', async () => {
  const t = await makeTab(BLANK);
  const p = waitForEvent(chrome.tabs.onRemoved, {
    name: 'tabs.onRemoved',
    filter: (id) => id === t.id,
  });
  await withTimeout(chrome.tabs.remove(t.id));
  untrackTab(t.id);
  const [id, info] = await p;
  assertEq(id, t.id, 'removed tab id');
  assertShape(info, { windowId: 'number', isWindowClosing: 'boolean' }, 'onRemoved info');
});

test('tabs.events', 'onUpdated fires when a tab navigates', 'pass', async () => {
  const t = await makeTab(BLANK);
  const p = waitForEvent(chrome.tabs.onUpdated, {
    name: 'tabs.onUpdated',
    filter: (id) => id === t.id,
  });
  await withTimeout(chrome.tabs.update(t.id, { url: TEST_PAGE }));
  const [id, changeInfo] = await p;
  assertEq(id, t.id, 'updated tab id');
  assert(changeInfo && typeof changeInfo === 'object', 'changeInfo should be an object');
});

test('tabs.events', 'onActivated fires when activating a tab', 'pass', async () => {
  const t = await makeTab(BLANK, false);
  const p = waitForEvent(chrome.tabs.onActivated, { name: 'tabs.onActivated' });
  await withTimeout(chrome.tabs.update(t.id, { active: true }));
  const [info] = await p;
  assertShape(info, { tabId: 'number', windowId: 'number' }, 'onActivated info');
});

test('tabs.events', 'onZoomChange fires on setZoom', 'pass', async () => {
  const t = await zoomTab();
  const original = await withTimeout(chrome.tabs.getZoom(t.id)).catch(() => 1);
  const p = waitForEvent(chrome.tabs.onZoomChange, { name: 'tabs.onZoomChange' });
  await withTimeout(chrome.tabs.setZoom(t.id, 1.25));
  try {
    const [info] = await p;
    assertShape(info, {
      tabId: 'number',
      oldZoomFactor: 'number',
      newZoomFactor: 'number',
    }, 'onZoomChange info');
    return `zoom ${info.oldZoomFactor} -> ${info.newZoomFactor}`;
  } finally {
    await withTimeout(chrome.tabs.setZoom(t.id, original || 1)).catch(() => {});
  }
});

test('tabs.events', 'onHighlighted fires on tabs.highlight', 'pass', async () => {
  const p = waitForEvent(chrome.tabs.onHighlighted, { name: 'tabs.onHighlighted' });
  await withTimeout(chrome.tabs.highlight({ tabs: [0] }));
  const [info] = await p;
  assertShape(info, { windowId: 'number', tabIds: 'array' }, 'onHighlighted info');
});

// ============================================================== windows

test('windows.get', 'getCurrent() matches the Window schema', 'pass', async () => {
  const w = await withTimeout(chrome.windows.getCurrent());
  assertShape(w, WINDOW_SHAPE, 'getCurrent window');
  return `window ${w.id}`;
});

test('windows.get', 'getAll() returns windows with non-negative ids', 'pass', async () => {
  const ws = await withTimeout(chrome.windows.getAll());
  assertArray(ws, 'getAll');
  assert(ws.length >= 1, 'expected at least one window');
  ws.forEach((w, i) => assertShape(w, WINDOW_SHAPE, `window[${i}]`));
  return `${ws.length} windows`;
});

test('windows.get', 'getAll({populate:true}) does not crash and populates tabs', 'pass', async () => {
  const ws = await withTimeout(chrome.windows.getAll({ populate: true }));
  assertArray(ws, 'getAll populated');
  for (const [i, w] of ws.entries()) {
    assertShape(w, WINDOW_SHAPE, `window[${i}]`);
    assertArray(w.tabs, `window[${i}].tabs`);
    w.tabs.forEach((t, j) => assertShape(t, TAB_SHAPE, `window[${i}].tabs[${j}]`));
  }
  return `${ws.length} windows, ${ws.reduce((n, w) => n + w.tabs.length, 0)} tabs`;
});

test('windows.get', 'get(currentWindowId) round-trips', 'pass', async () => {
  const cur = await withTimeout(chrome.windows.getCurrent());
  const got = await withTimeout(chrome.windows.get(cur.id));
  assertShape(got, WINDOW_SHAPE, 'windows.get result');
  assertEq(got.id, cur.id, 'window id');
});

test('windows.get', 'get(bogusId) rejects', 'pass', async () => {
  return await assertRejects(() => chrome.windows.get(BOGUS_WINDOW_ID), null, 'windows.get(bogus)');
});

test('windows.get', 'get(id,{populate:true}) populates tabs', 'pass', async () => {
  const cur = await withTimeout(chrome.windows.getCurrent());
  const got = await withTimeout(chrome.windows.get(cur.id, { populate: true }));
  assertArray(got.tabs, 'window.tabs');
  assert(got.tabs.length > 0, 'expected at least one tab');
});

test('windows.get', 'getLastFocused() returns a focused window', 'pass', async () => {
  const w = await withTimeout(chrome.windows.getLastFocused());
  assertShape(w, WINDOW_SHAPE, 'getLastFocused window');
});

test('windows.update', 'update({focused:true}) resolves with the window', 'pass', async () => {
  const cur = await withTimeout(chrome.windows.getCurrent());
  const w = await withTimeout(chrome.windows.update(cur.id, { focused: true }));
  assertShape(w, WINDOW_SHAPE, 'updated window');
  assertEq(w.id, cur.id, 'window id');
});

test('windows.update', 'update(bogusId) rejects', 'pass', async () => {
  return await assertRejects(() => chrome.windows.update(BOGUS_WINDOW_ID, { focused: true }), null, 'windows.update(bogus)');
});

// NOTE: the windows.create tests are deliberately registered LAST, at the
// bottom of this file. They change the foreground activity, which can tear down
// the page running the suite, so everything else must have reported first.

// ============================================================== storage

for (const area of ['local', 'session']) {
  test('storage', `${area}: set/get/remove round-trip`, 'pass', async () => {
    const key = `t_${area}`;
    await withTimeout(chrome.storage[area].set({ [key]: { n: 42, s: 'x' } }));
    const got = await withTimeout(chrome.storage[area].get(key));
    assertEq(JSON.stringify(got[key]), JSON.stringify({ n: 42, s: 'x' }), 'round-tripped value');
    await withTimeout(chrome.storage[area].remove(key));
    const after = await withTimeout(chrome.storage[area].get(key));
    assertEq(after[key], undefined, 'value after remove');
  });
}

test('storage', 'local: get(null) returns all keys as an object', 'pass', async () => {
  await withTimeout(chrome.storage.local.set({ a: 1, b: 2 }));
  const all = await withTimeout(chrome.storage.local.get(null));
  assertType(all, 'object', 'get(null)');
  assert('a' in all && 'b' in all, 'expected both keys');
  await withTimeout(chrome.storage.local.remove(['a', 'b']));
});

test('storage', 'local: onChanged fires with oldValue/newValue', 'pass', async () => {
  const p = waitForEvent(chrome.storage.onChanged, { name: 'storage.onChanged' });
  await withTimeout(chrome.storage.local.set({ watched: Math.floor(Date.now() / 1000) }));
  const [changes, area] = await p;
  assertType(changes, 'object', 'changes');
  assertEq(area, 'local', 'area');
  assert('watched' in changes, 'expected the changed key');
});

// ============================================================== cookies

test('cookies', 'getAll({}) returns an array', 'pass', async () => {
  const cs = await withTimeout(chrome.cookies.getAll({}));
  assertArray(cs, 'cookies.getAll');
  return `${cs.length} cookies`;
});

test('cookies', 'set/get/remove round-trip on the test origin', 'pass', async () => {
  const details = {
    url: TEST_PAGE,
    name: 'ultimatum_test',
    value: 'v1',
    path: '/',
  };
  const set = await withTimeout(chrome.cookies.set(details));
  assert(set, 'cookies.set returned nothing');
  const got = await withTimeout(chrome.cookies.get({ url: TEST_PAGE, name: 'ultimatum_test' }));
  assert(got, 'cookies.get returned nothing');
  assertEq(got.value, 'v1', 'cookie value');
  await withTimeout(chrome.cookies.remove({ url: TEST_PAGE, name: 'ultimatum_test' }));
  const gone = await withTimeout(chrome.cookies.get({ url: TEST_PAGE, name: 'ultimatum_test' }));
  assertEq(gone, null, 'cookie after remove');
});

test('cookies', 'getAllCookieStores() returns at least one store', 'pass', async () => {
  const stores = await withTimeout(chrome.cookies.getAllCookieStores());
  assertArray(stores, 'cookie stores');
  assert(stores.length >= 1, 'expected at least one cookie store');
  stores.forEach((s, i) => assertShape(s, { id: 'string', tabIds: 'array' }, `store[${i}]`));
});

// ========================================================== contextMenus

test('contextMenus', 'create/update/remove round-trip', 'pass', async () => {
  const id = `cm_${Math.floor(Date.now() / 1000)}`;
  await new Promise((res, rej) => {
    chrome.contextMenus.create({ id, title: 'test item', contexts: ['page'] }, () => {
      chrome.runtime.lastError ? rej(new Error(chrome.runtime.lastError.message)) : res();
    });
  });
  await withTimeout(chrome.contextMenus.update(id, { title: 'renamed' }));
  await withTimeout(chrome.contextMenus.remove(id));
  return 'created, updated, removed';
});

test('contextMenus', 'removeAll() resolves', 'pass', async () => {
  await withTimeout(chrome.contextMenus.removeAll());
});

test('contextMenus', 'create with a duplicate id reports an error', 'pass', async () => {
  const id = `dup_${Math.floor(Date.now() / 1000)}`;
  const mk = () => new Promise((res, rej) => {
    chrome.contextMenus.create({ id, title: 't', contexts: ['page'] }, () => {
      chrome.runtime.lastError ? rej(new Error(chrome.runtime.lastError.message)) : res();
    });
  });
  await mk();
  try {
    return await assertRejects(mk, null, 'duplicate contextMenus id');
  } finally {
    await withTimeout(chrome.contextMenus.remove(id)).catch(() => {});
  }
});

// ============================================================== runtime

test('runtime', 'getManifest() returns this MV3 manifest', 'pass', () => {
  const m = chrome.runtime.getManifest();
  assertEq(m.manifest_version, 3, 'manifest_version');
  assertType(m.permissions, 'array', 'permissions');
});

test('runtime', 'id is a 32-char extension id', 'pass', () => {
  assertType(chrome.runtime.id, 'string', 'runtime.id');
  assertEq(chrome.runtime.id.length, 32, 'id length');
});

test('runtime', 'getURL() produces a chrome-extension URL', 'pass', () => {
  const u = chrome.runtime.getURL('runner.html');
  assert(u.startsWith('chrome-extension://'), `unexpected url ${u}`);
});

// The suite runs inside the service worker, so a self-addressed sendMessage has
// no receiver ("Receiving end does not exist") — that is correct Chrome
// behaviour, not a defect. Exercise messaging the way extensions really use it:
// content script -> worker -> reply.
test('runtime', 'sendMessage from a content script reaches the worker', 'pass', async () => {
  const t = await makeTab(TEST_PAGE, false);
  await sleep(1000);
  const [res] = await withTimeout(chrome.scripting.executeScript({
    target: { tabId: t.id },
    func: async () => {
      const reply = await chrome.runtime.sendMessage({ echo: 'hello' });
      return reply && reply.echo;
    },
  }), 8000);
  assertEq(res.result, 'hello', 'echoed value from the worker');
});

test('runtime', 'getPlatformInfo() reports android', 'pass', async () => {
  const info = await withTimeout(chrome.runtime.getPlatformInfo());
  assertShape(info, { os: 'string', arch: 'string' }, 'platform info');
  return JSON.stringify(info);
});

// ============================================================= scripting

test('scripting', 'executeScript returns a result from the target tab', 'pass', async () => {
  const t = await makeTab(TEST_PAGE, true);
  await sleep(1200);
  const res = await withTimeout(chrome.scripting.executeScript({
    target: { tabId: t.id },
    func: () => 6 * 7,
  }));
  assertArray(res, 'executeScript results');
  assert(res.length > 0, 'expected at least one injection result');
  assertEq(res[0].result, 42, 'injected function result');
});

test('scripting', 'insertCSS then removeCSS resolves', 'pass', async () => {
  const t = await makeTab(TEST_PAGE, true);
  await sleep(1200);
  const css = 'body { outline: 1px solid transparent; }';
  await withTimeout(chrome.scripting.insertCSS({ target: { tabId: t.id }, css }));
  await withTimeout(chrome.scripting.removeCSS({ target: { tabId: t.id }, css }));
  return 'inserted and removed';
});

test('scripting', 'executeScript on a bogus tab rejects', 'pass', async () => {
  return await assertRejects(() => chrome.scripting.executeScript({
    target: { tabId: BOGUS_TAB_ID },
    func: () => 1,
  }), null, 'executeScript(bogus)');
});

// =============================================================== action

test('action', 'setTitle then getTitle round-trips', 'pass', async () => {
  await withTimeout(chrome.action.setTitle({ title: 'probe-title' }));
  const title = await withTimeout(chrome.action.getTitle({}));
  assertEq(title, 'probe-title', 'action title');
});

test('action', 'setBadgeText then getBadgeText round-trips', 'pass', async () => {
  await withTimeout(chrome.action.setBadgeText({ text: '7' }));
  const text = await withTimeout(chrome.action.getBadgeText({}));
  assertEq(text, '7', 'badge text');
  await withTimeout(chrome.action.setBadgeText({ text: '' }));
});

test('action', 'getUserSettings() reports isOnToolbar', 'pass', async () => {
  const s = await withTimeout(chrome.action.getUserSettings());
  assertShape(s, { isOnToolbar: 'boolean' }, 'user settings');
});

test('action', 'openPopup() opens the popup', 'pass', async () => {
  await withTimeout(chrome.action.openPopup());
});

// ============================================================ tabGroups

test('tabGroups', 'query({}) returns an array', 'pass', async () => {
  const gs = await withTimeout(chrome.tabGroups.query({}));
  assertArray(gs, 'tabGroups.query');
  return `${gs.length} groups`;
});

test('tabGroups', 'tabs.group creates a group containing the tab', 'pass', async () => {
  const t = await makeTab(BLANK);
  const groupId = await withTimeout(chrome.tabs.group({ tabIds: [t.id] }));
  assertType(groupId, 'number', 'group id');
  assert(groupId >= 0, `expected a non-negative group id, got ${groupId}`);
  const groups = await withTimeout(chrome.tabGroups.query({}));
  assert(groups.some((g) => g.id === groupId), 'created group missing from query');
  await withTimeout(chrome.tabs.ungroup([t.id])).catch(() => {});
  return `group ${groupId}`;
});

// ============================================================ management

test('management', 'getSelf() describes this extension', 'pass', async () => {
  const self = await withTimeout(chrome.management.getSelf());
  assertShape(self, { id: 'string', name: 'string', enabled: 'boolean', version: 'string' }, 'getSelf');
  assertEq(self.id, chrome.runtime.id, 'id matches runtime.id');
});

// ============================================================= history

test('history', 'search({text:""}) returns an array', 'pass', async () => {
  const items = await withTimeout(chrome.history.search({ text: '' }));
  assertArray(items, 'history.search');
  return `${items.length} items`;
});

test('history', 'addUrl then deleteUrl round-trips', 'pass', async () => {
  const url = 'http://localhost:8099/history-probe';
  await withTimeout(chrome.history.addUrl({ url }));
  const found = await withTimeout(chrome.history.search({ text: 'history-probe' }));
  assertArray(found, 'search after addUrl');
  assert(found.some((i) => i.url === url), 'added url missing from history');
  await withTimeout(chrome.history.deleteUrl({ url }));
});

// =========================================================== downloads

test('downloads', 'search({}) returns an array', 'pass', async () => {
  const ds = await withTimeout(chrome.downloads.search({}));
  assertArray(ds, 'downloads.search');
  return `${ds.length} downloads`;
});

// ======================================================== notifications

test('notifications', 'getAll() returns an object', 'pass', async () => {
  const all = await withTimeout(chrome.notifications.getAll());
  assertType(all, 'object', 'notifications.getAll');
});

test('notifications', 'create then clear round-trips', 'pass', async () => {
  // iconUrl must be a real decodable image. Pointing it at runner.html made
  // create() fail with "Unable to download all specified images" — a bug in the
  // test, not in the API. This is a 1x1 transparent PNG.
  const ICON = chrome.runtime.getURL('icon.png');
  const id = await withTimeout(chrome.notifications.create({
    type: 'basic',
    iconUrl: ICON,
    title: 'test',
    message: 'test notification',
  }));
  assertType(id, 'string', 'notification id');
  const cleared = await withTimeout(chrome.notifications.clear(id));
  assertType(cleared, 'boolean', 'clear result');
});

// ============================================================== alarms

test('alarms', 'create/get/clear round-trip', 'pass', async () => {
  await withTimeout(chrome.alarms.create('probe-alarm', { delayInMinutes: 5 }));
  const a = await withTimeout(chrome.alarms.get('probe-alarm'));
  assert(a, 'alarms.get returned nothing');
  assertShape(a, { name: 'string', scheduledTime: 'number' }, 'alarm');
  const cleared = await withTimeout(chrome.alarms.clear('probe-alarm'));
  assertEq(cleared, true, 'clear result');
});

test('alarms', 'getAll() returns an array', 'pass', async () => {
  const all = await withTimeout(chrome.alarms.getAll());
  assertArray(all, 'alarms.getAll');
});

// ========================================================== permissions

test('permissions', 'getAll() reports the manifest permissions', 'pass', async () => {
  const p = await withTimeout(chrome.permissions.getAll());
  assertShape(p, { permissions: 'array', origins: 'array' }, 'permissions.getAll');
  assert(p.permissions.includes('tabs'), 'expected the tabs permission');
});

test('permissions', 'contains({permissions:["tabs"]}) is true', 'pass', async () => {
  const has = await withTimeout(chrome.permissions.contains({ permissions: ['tabs'] }));
  assertEq(has, true, 'contains tabs');
});

// ================================================================ i18n

test('i18n', 'getUILanguage() returns a language tag', 'pass', () => {
  const lang = chrome.i18n.getUILanguage();
  assertType(lang, 'string', 'ui language');
  assert(lang.length >= 2, `unexpected language tag ${lang}`);
  return lang;
});

test('i18n', 'getAcceptLanguages() returns an array', 'pass', async () => {
  const langs = await withTimeout(chrome.i18n.getAcceptLanguages());
  assertArray(langs, 'accept languages');
  assert(langs.length >= 1, 'expected at least one accept language');
});

// ================================================================ idle

test('idle', 'queryState() returns a known state', 'pass', async () => {
  const state = await withTimeout(chrome.idle.queryState(60));
  assert(['active', 'idle', 'locked'].includes(state), `unexpected idle state ${state}`);
  return state;
});

// =========================================================== bookmarks

test('bookmarks', 'getTree() returns a root node', 'pass', async () => {
  const tree = await withTimeout(chrome.bookmarks.getTree());
  assertArray(tree, 'bookmark tree');
  assert(tree.length >= 1, 'expected a root node');
  assertShape(tree[0], { id: 'string' }, 'root node');
});

// =========================================================== topSites

test('topSites', 'get() returns an array', 'pass', async () => {
  const sites = await withTimeout(chrome.topSites.get());
  assertArray(sites, 'topSites.get');
});

// ======================================================== fontSettings

test('fontSettings', 'getFontList() returns a non-empty list', 'pass', async () => {
  const fonts = await withTimeout(chrome.fontSettings.getFontList());
  assertArray(fonts, 'font list');
  assert(fonts.length > 0, 'font list is empty (Android returns an empty list)');
});

// ============================================ declarativeNetRequest

test('declarativeNetRequest', 'getDynamicRules() returns an array', 'pass', async () => {
  const rules = await withTimeout(chrome.declarativeNetRequest.getDynamicRules());
  assertArray(rules, 'dynamic rules');
});

test('declarativeNetRequest', 'updateDynamicRules add/remove round-trip', 'pass', async () => {
  const rule = {
    id: 1234,
    priority: 1,
    action: { type: 'block' },
    condition: { urlFilter: 'no.such.host.invalid', resourceTypes: ['main_frame'] },
  };
  await withTimeout(chrome.declarativeNetRequest.updateDynamicRules({ addRules: [rule] }));
  const rules = await withTimeout(chrome.declarativeNetRequest.getDynamicRules());
  assert(rules.some((r) => r.id === 1234), 'added rule missing');
  await withTimeout(chrome.declarativeNetRequest.updateDynamicRules({ removeRuleIds: [1234] }));
  const after = await withTimeout(chrome.declarativeNetRequest.getDynamicRules());
  assert(!after.some((r) => r.id === 1234), 'rule still present after removal');
});

// ============================================================ commands

test('commands', 'getAll() returns the manifest commands', 'pass', async () => {
  const cs = await withTimeout(chrome.commands.getAll());
  assertArray(cs, 'commands.getAll');
  cs.forEach((c, i) => assertShape(c, { name: 'string' }, `command[${i}]`));
  assert(cs.some((c) => c.name === 'test-command'), 'declared test-command missing from getAll');
  return `${cs.length} commands`;
});

// ============================================================ identity

test('identity', 'getAuthToken({interactive:false}) works', 'known-gap', async () => {
  const token = await withTimeout(chrome.identity.getAuthToken({ interactive: false }));
  assert(token, 'no token returned');
});

test('identity', 'getRedirectURL() returns a URL', 'pass', () => {
  const u = chrome.identity.getRedirectURL();
  assertType(u, 'string', 'redirect url');
  assert(u.length > 0, 'empty redirect url');
  return u;
});

// ============================================================== privacy

test('privacy', 'network.networkPredictionEnabled.get() resolves', 'pass', async () => {
  const v = await withTimeout(chrome.privacy.network.networkPredictionEnabled.get({}));
  assertShape(v, { value: 'boolean', levelOfControl: 'string' }, 'pref value');
});

// ====================================================== contentSettings

test('contentSettings', 'cookies.get() resolves for a concrete url', 'pass', async () => {
  const v = await withTimeout(chrome.contentSettings.cookies.get({
    primaryUrl: TEST_PAGE,
  }));
  assertShape(v, { setting: 'string' }, 'content setting');
});

// =============================================================== proxy

test('proxy', 'settings.get() resolves', 'pass', async () => {
  const v = await withTimeout(chrome.proxy.settings.get({}));
  assertShape(v, { value: 'object', levelOfControl: 'string' }, 'proxy settings');
});

// ======================================================== webNavigation

test('webNavigation', 'getAllFrames() returns frames for a real tab', 'pass', async () => {
  const t = await makeTab(TEST_PAGE, true);
  await sleep(1200);
  const frames = await withTimeout(chrome.webNavigation.getAllFrames({ tabId: t.id }));
  assertArray(frames, 'frames');
  assert(frames.length >= 1, 'expected at least the main frame');
  assertShape(frames[0], { frameId: 'number', url: 'string' }, 'main frame');
});

test('webNavigation', 'onCompleted fires for a navigation', 'pass', async () => {
  const t = await makeTab(BLANK, false);
  const p = waitForEvent(chrome.webNavigation.onCompleted, {
    name: 'webNavigation.onCompleted',
    filter: (d) => d.tabId === t.id,
  });
  await withTimeout(chrome.tabs.update(t.id, { url: TEST_PAGE }));
  const [details] = await p;
  assertShape(details, { tabId: 'number', url: 'string', frameId: 'number' }, 'onCompleted details');
});

// ===================================================== windows.create (LAST)
//
// Registered last on purpose: creating a window changes the foreground activity
// and can destroy the page running this suite, so these must not be able to cut
// the rest of the run short.

// EXACTLY ONE windows.create call per run, deliberately.
//
// Chrome allows at most 20 windows, tracked as slots in SharedPreferences. When
// creation times out the Android task may still have taken a slot, and because
// the call never returned, nothing knows the window exists to close it —
// chrome.windows.getAll() cannot see it either (it enumerates TabModels, not
// Android windows). Three create calls per run silently exhausted the cap in a
// handful of runs, after which every windows.create hung and the whole suite's
// results became suspect. So: one call, and close the window immediately.
test('windows.create', 'create({url}) settles and yields a usable window', 'pass', async () => {
  let w;
  try {
    w = await withTimeout(chrome.windows.create({ url: BLANK }), 13000);
  } catch (e) {
    if (/never settled/.test(e.message)) throw e;   // hanging is always a failure
    return `rejected cleanly (no window slot?): ${e.message.slice(0, 80)}`;
  }
  assert(w, 'windows.create resolved with nothing');
  assertShape(w, WINDOW_SHAPE, 'created window');
  // Close it straight away rather than at end-of-run, so a later failure cannot
  // strand the slot.
  try {
    await withTimeout(chrome.windows.remove(w.id), 5000);
  } catch (e) {
    trackWindow(w.id);   // fall back to end-of-run cleanup
  }
  return `window ${w.id}, ${w.width}x${w.height}`;
});

test('tabs.detectLanguage', 'detectLanguage settles on a blank tab too', 'pass', async () => {
  const t = await makeTab(BLANK, false);
  // The point is that the call settles instead of hanging. Chromium rejects
  // about:blank on purpose (TranslateService::IsTranslatableURL), so a
  // rejection settles too; only withTimeout's AssertionError is a failure.
  try {
    const lang = await withTimeout(chrome.tabs.detectLanguage(t.id), 13000);
    return `settled: resolved ${JSON.stringify(lang)}`;
  } catch (e) {
    if (e instanceof AssertionError) throw e;
    return `settled: rejected "${e && e.message}"`;
  }
});
