// MV2 content script; reports in so the background can confirm it was injected.
chrome.runtime.sendMessage({ mv2ContentScript: true });
