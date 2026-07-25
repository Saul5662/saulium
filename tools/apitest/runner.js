// Viewer only. The suite runs in the service worker (see sw.js) so that closing
// this page, or anything that changes the foreground activity, cannot kill the
// run. This polls chrome.storage.local and renders whatever the worker published.

const sum = document.getElementById('sum');
const now = document.getElementById('now');
const out = document.getElementById('out');

const ORDER = ['REGRESSION', 'FIXED', 'KNOWN-GAP', 'SKIP', 'PASS'];
const STATE_KEY = 'suiteState';

function render(state) {
  const results = state.results || [];
  const counts = {};
  for (const r of results) counts[r.outcome] = (counts[r.outcome] || 0) + 1;

  const phase = state.phase === 'done' ? 'complete'
              : state.phase === 'crashed' ? `runner error: ${state.error}`
              : 'running…';
  sum.innerHTML =
      `<b>${results.length}/${state.total || '?'}</b> ${phase}<br>` +
      ORDER.filter((o) => counts[o])
           .map((o) => `<span class="${o}">${counts[o]} ${o}</span>`)
           .join(' &nbsp; ') +
      (state.swept ? `<br><span class="SKIP">swept ${state.swept} leftover tab(s)</span>` : '');

  now.textContent = state.phase === 'done'
      ? `finished — ${(state.cleanup && state.cleanup.notes || []).join('; ') || 'tabs cleaned up'}`
      : (state.current || '');

  const groups = {};
  for (const o of ORDER) {
    for (const r of results.filter((x) => x.outcome === o)) (groups[o] ||= []).push(r);
  }
  let html = '';
  for (const [outcome, rows] of Object.entries(groups)) {
    html += `<h2>${outcome} (${rows.length})</h2><table>`;
    for (const r of rows) {
      const detail = outcome === 'PASS' && r.detail === 'ok' ? '' : (r.detail || '');
      html += `<tr><td class="o ${outcome}">${outcome}</td>` +
              `<td class="n">${r.group}<br><span class="d">${r.name}</span></td>` +
              `<td class="d">${detail.replace(/</g, '&lt;')}</td></tr>`;
    }
    html += '</table>';
  }
  out.innerHTML = html;
}

(async () => {
  sum.textContent = 'starting suite in the service worker…';
  try {
    await chrome.runtime.sendMessage('run-tests');
  } catch (e) {
    sum.textContent = `could not start the worker: ${e && e.message}`;
    return;
  }

  // Poll rather than subscribe: if this page is closed and reopened mid-run it
  // simply picks the report back up.
  setInterval(async () => {
    const got = await chrome.storage.local.get(STATE_KEY).catch(() => null);
    if (got && got[STATE_KEY]) render(got[STATE_KEY]);
  }, 1000);
})();
