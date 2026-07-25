// MV2 persistent background page. Reports what MV2-only surfaces exist.
var report = {
  manifestVersion: chrome.runtime.getManifest().manifest_version,
  hasBrowserAction: typeof chrome.browserAction !== 'undefined',
  hasPageAction: typeof chrome.pageAction !== 'undefined',
  hasExtensionApi: typeof chrome.extension !== 'undefined',
  hasBackgroundPage: typeof chrome.extension !== 'undefined' &&
                     typeof chrome.extension.getBackgroundPage === 'function',
  hasWebRequestBlocking: typeof chrome.webRequest !== 'undefined',
  hasTabsExecuteScript: typeof chrome.tabs.executeScript === 'function',
  hasXHR: typeof XMLHttpRequest !== 'undefined'
};
chrome.storage.local.set({ mv2report: report });
// MV2 XHR from a background page — an MV3 service worker cannot do this at all.
try {
  var xhr = new XMLHttpRequest();
  xhr.open('POST', 'http://localhost:8099/results', true);
  xhr.setRequestHeader('Content-Type', 'application/json');
  xhr.send(JSON.stringify({ suite: 'mv2-probe', tag: 'final', results: [], mv2: report }));
} catch (e) {
  report.xhrError = String(e);
}
