// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// DbProxy browser sample: a query form over the DbProxy ADO.NET provider (async or sync API).
// With ?selftest=1&server=…&target=… it runs the built-in self-test instead (used by the automated check);
// with ?lifecycle=1&server=…&target=… it opens a connection with a transaction and keeps it (page-unload check).
import { dotnet } from './_framework/dotnet.js'

const params = new URLSearchParams(location.search);
const $ = id => document.getElementById(id);
for (const k of ['server', 'target', 'user', 'sql']) if (params.get(k)) $(k).value = params.get(k);

const { getAssemblyExports, getConfig, runMain } = await dotnet.create();
await runMain();
const exports = await getAssemblyExports(getConfig().mainAssemblyName);
const demo = exports.DbProxyDemo;

if (params.get('lifecycle') === '1') {
  try {
    $('out').textContent = await demo.HoldSessionAsync($('server').value, $('target').value);
    document.title = 'held';
  } catch (e) {
    $('out').textContent = 'FAILED: ' + e;
    document.title = 'failed';
  }
}

if (params.get('selftest') === '1') {
  const out = $('out');
  try {
    out.textContent += await demo.RunAsync($('server').value, $('target').value) + '\n';
    out.textContent += demo.RunSync($('server').value, $('target').value) + '\n';
    out.textContent += demo.RunSyncDisabled($('server').value, $('target').value) + '\n';
    out.textContent += 'JSPI (WebAssembly.Suspending) available in this browser: ' + (typeof WebAssembly.Suspending === 'function');
    document.title = 'done';
  } catch (e) {
    out.textContent += 'FAILED: ' + e;
    document.title = 'failed';
  }
}

const escapeHtml = s => s === null ? '<i>NULL</i>' : String(s).replace(/[&<>"]/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' })[c]);

$('status').textContent = 'Ready.';
$('run').disabled = false;
$('query').addEventListener('submit', async e => {
  e.preventDefault();
  $('run').disabled = true;
  $('status').textContent = 'Running…';
  $('result').innerHTML = '';
  const json = await demo.QueryAsync($('server').value, $('target').value, $('user').value, $('password').value,
    $('sql').value, $('sync').checked, 500);
  const r = JSON.parse(json);
  if (r.error !== undefined) {
    $('status').innerHTML = `<span class="error">${escapeHtml(r.type)}${r.kind ? ' (kind ' + escapeHtml(r.kind) + ')' : ''}` +
      `${r.number ? ' number ' + r.number : ''}${r.providerException ? ' from ' + escapeHtml(r.providerException) : ''}:\n${escapeHtml(r.error)}</span>\n(${r.elapsedMs} ms)`;
  } else {
    $('status').textContent = `${r.rowCount} rows in ${r.elapsedMs} ms (${r.syncStrategy}) — database ${r.database}, server version ${r.server}` +
      (r.rowCount > r.rows.length ? ` — showing the first ${r.rows.length}` : '');
    const head = '<tr>' + r.columns.map(c => `<th>${escapeHtml(c.name)}<br><small>${escapeHtml(c.dataType)} → ${escapeHtml(c.type)}</small></th>`).join('') + '</tr>';
    const body = r.rows.map(row => '<tr>' + row.map(v => `<td>${escapeHtml(v)}</td>`).join('') + '</tr>').join('');
    $('result').innerHTML = `<table>${head}${body}</table>`;
  }
  $('run').disabled = false;
  document.title = 'query-done';
});
