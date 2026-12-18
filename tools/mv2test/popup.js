var bg = chrome.extension.getBackgroundPage();
document.getElementById('o').textContent = bg
    ? bg.results.map(function (r) { return r.outcome + '  ' + r.name; }).join('\n')
    : 'background page unavailable';
