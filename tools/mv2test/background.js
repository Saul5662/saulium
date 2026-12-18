// MV2 persistent background page. Exercises the surfaces only MV2 has and
// POSTs one PASS/REGRESSION row per check to the suite listener on :8099.
var PAGE = 'http://localhost:8099/mv2-page';
var BLOCKED = 'http://localhost:8099/mv2-blocked';
var results = [];
var contentScriptSeen = false;

function check(name, ok, detail) {
  results.push({ name: name, outcome: ok ? 'PASS' : 'REGRESSION', detail: String(detail) });
}

check('manifest_version is 2', chrome.runtime.getManifest().manifest_version === 2,
      chrome.runtime.getManifest().manifest_version);
check('chrome.browserAction present', typeof chrome.browserAction !== 'undefined', typeof chrome.browserAction);
check('extension.getBackgroundPage() returns this page',
      chrome.extension && chrome.extension.getBackgroundPage() === window, 'identity');
check('XMLHttpRequest available in background', typeof XMLHttpRequest !== 'undefined', typeof XMLHttpRequest);

// Blocking webRequest: the MV2 capability content blockers depend on.
chrome.webRequest.onBeforeRequest.addListener(
    function () { return { cancel: true }; },
    { urls: [BLOCKED + '*'] }, ['blocking']);

chrome.runtime.onMessage.addListener(function (msg) {
  if (msg && msg.mv2ContentScript) contentScriptSeen = true;
});

function report() {
  var xhr = new XMLHttpRequest();
  xhr.open('POST', 'http://localhost:8099/results', true);
  xhr.setRequestHeader('Content-Type', 'application/json');
  xhr.send(JSON.stringify({ suite: 'mv2-probe', total: results.length, results: results,
                            cleanup: { notes: [] } }));
}

function probeBlocking(done) {
  var xhr = new XMLHttpRequest();
  xhr.open('GET', BLOCKED + '?t=' + Date.now(), true);
  xhr.onload = function () { check('webRequestBlocking cancels a request', false, 'loaded, status ' + xhr.status); done(); };
  xhr.onerror = function () { check('webRequestBlocking cancels a request', true, 'cancelled'); done(); };
  xhr.send();
}

function probeTab(done) {
  chrome.tabs.create({ url: PAGE, active: false }, function (tab) {
    var finished = false;
    function finish() {
      if (finished) return;
      finished = true;
      chrome.tabs.onUpdated.removeListener(onUpdated);
      chrome.tabs.remove(tab.id, function () { done(); });
    }
    function onUpdated(id, info) {
      if (id !== tab.id || info.status !== 'complete') return;
      chrome.tabs.executeScript(tab.id, { code: 'document.title' }, function (res) {
        var err = chrome.runtime.lastError;
        check('tabs.executeScript runs code', !err && res && res[0] === 'suite page',
              err ? err.message : JSON.stringify(res));
        // Give the content script's message a moment to arrive.
        setTimeout(function () {
          check('content_scripts inject and message the background', contentScriptSeen, contentScriptSeen);
          finish();
        }, 1000);
      });
    }
    chrome.tabs.onUpdated.addListener(onUpdated);
    setTimeout(function () {
      if (!finished) { check('test tab finished loading', false, 'timed out after 15s'); finish(); }
    }, 15000);
  });
}

probeBlocking(function () { probeTab(report); });
