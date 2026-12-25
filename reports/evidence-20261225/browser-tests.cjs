'use strict';
// Real-browser checks through Chrome DevTools Protocol (no external automation packages).
const fs = require('node:fs');
const path = require('node:path');
const { spawn } = require('node:child_process');

const BASE = process.env.QA_BASE || 'http://127.0.0.1:18090';
const OUT = process.env.QA_OUT || path.join(__dirname, 'evidence');
const CHROME = 'C:/Program Files/Google/Chrome/Application/chrome.exe';
const PORT = 9333;
fs.mkdirSync(OUT, { recursive: true });
const sleep = ms => new Promise(r => setTimeout(r, ms));
let chrome;
class CDP {
  constructor(url) { this.url = url; this.id = 0; this.pending = new Map(); this.listeners = new Map(); }
  async connect() {
    this.ws = new WebSocket(this.url);
    await new Promise((resolve, reject) => {
      this.ws.addEventListener('open', resolve, { once: true });
      this.ws.addEventListener('error', reject, { once: true });
    });
    this.ws.addEventListener('message', event => {
      const msg = JSON.parse(String(event.data));
      if (msg.id) {
        const pending = this.pending.get(msg.id);
        if (pending) { this.pending.delete(msg.id); msg.error ? pending.reject(new Error(JSON.stringify(msg.error))) : pending.resolve(msg.result); }
      } else {
        for (const fn of this.listeners.get(msg.method) || []) fn(msg.params);
      }
    });
  }
  on(method, fn) { if (!this.listeners.has(method)) this.listeners.set(method, []); this.listeners.get(method).push(fn); }
  send(method, params = {}) {
    const id = ++this.id;
    return new Promise((resolve, reject) => {
      this.pending.set(id, { resolve, reject });
      this.ws.send(JSON.stringify({ id, method, params }));
    });
  }
}
async function waitFor(fn, timeout = 8000, interval = 100) {
  const end = Date.now() + timeout;
  let last;
  while (Date.now() < end) {
    try { last = await fn(); if (last) return last; } catch (e) { last = e.message; }
    await sleep(interval);
  }
  throw new Error('waitFor timeout, last=' + String(last));
}
(async () => {
  const checks = [];
  const check = (name, ok, detail = '') => { checks.push({ name, ok: !!ok, detail }); console.log((ok ? 'PASS ' : 'FAIL ') + name + (detail ? ' — ' + detail : '')); };
  const profile = path.join(OUT, 'chrome-profile');
  fs.rmSync(profile, { recursive: true, force: true });
  chrome = spawn(CHROME, ['--headless=new', '--no-sandbox', '--disable-gpu', '--disable-dev-shm-usage',
    '--remote-debugging-port=' + PORT, '--user-data-dir=' + profile, '--window-size=1440,1000', 'about:blank'],
    { stdio: 'ignore' });
  try {
    let version;
    await waitFor(async () => {
      const r = await fetch(`http://127.0.0.1:${PORT}/json/version`);
      version = await r.json(); return version.webSocketDebuggerUrl;
    }, 15000);
    const pages = await (await fetch(`http://127.0.0.1:${PORT}/json/list`)).json();
    const page = pages.find(p => p.type === 'page');
    const cdp = new CDP(page.webSocketDebuggerUrl);
    await cdp.connect();
    await cdp.send('Page.enable'); await cdp.send('Runtime.enable'); await cdp.send('Network.enable');
    await cdp.send('Log.enable');
    await cdp.send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false });
    const consoleErrors = [], exceptions = [], badResponses = [], requests = [];
    cdp.on('Runtime.consoleAPICalled', p => { if (p.type === 'error') consoleErrors.push(p.args.map(a => a.value ?? a.description ?? '').join(' ')); });
    cdp.on('Runtime.exceptionThrown', p => exceptions.push(p.exceptionDetails.exception?.description || p.exceptionDetails.text));
    cdp.on('Log.entryAdded', p => { if (p.entry.level === 'error' && !/favicon\.ico/.test(p.entry.url || '')) consoleErrors.push(p.entry.text + ' ' + (p.entry.url || '')); });
    cdp.on('Network.responseReceived', p => {
      if (p.response.url.includes('/api/')) requests.push({ url: p.response.url, status: p.response.status });
      if (p.response.status >= 400 && !p.response.url.endsWith('/favicon.ico')) badResponses.push(p.response.status + ' ' + p.response.url);
    });
    const evaluate = async expression => {
      const r = await cdp.send('Runtime.evaluate', { expression, returnByValue: true, awaitPromise: true });
      if (r.exceptionDetails) throw new Error(r.exceptionDetails.exception?.description || r.exceptionDetails.text);
      return r.result.value;
    };
    const goto = async url => {
      await cdp.send('Page.navigate', { url });
      await waitFor(async () => await evaluate('document.readyState') === 'complete', 15000, 150);
    };
    const shot = async name => {
      const r = await cdp.send('Page.captureScreenshot', { format: 'png', captureBeyondViewport: false });
      fs.writeFileSync(path.join(OUT, name), Buffer.from(r.data, 'base64'));
    };
    const text = sel => evaluate(`document.querySelector(${JSON.stringify(sel)})?.textContent || ''`);
    const count = sel => evaluate(`document.querySelectorAll(${JSON.stringify(sel)}).length`);
    const waitText = (sel, contains, timeout = 10000) => waitFor(async () => {
      const t = await text(sel); return t.includes(contains) ? t : false;
    }, timeout, 150);

    // ---------------- index.html ----------------
    await goto(BASE + '/index.html');
    await waitFor(async () => (await text('#employeePageInfo')).includes('共 '), 10000, 150);
    await sleep(800);
    check('U01_index_title', (await evaluate('document.title')) === '人脸考勤终端', await evaluate('document.title'));
    check('U02_index_employee_page_1', (await count('#employees tr')) === 10 && (await text('#employeePageInfo')).includes('共 12 名员工') && (await text('#employeePagePosition')).includes('第 1 / 2 页'),
      `${await count('#employees tr')} rows, ${await text('#employeePageInfo')}, ${await text('#employeePagePosition')}`);
    check('U03_index_cloud_connected', (await text('#cloudState')).includes('已连接') && (await text('#cloudState')).includes('缓存可用') && (await text('#templates')).includes('14 名员工'),
      `${await text('#cloudState')} / ${await text('#templates')}`);
    check('U04_index_camera_disabled_closed', !(await evaluate('document.getElementById("cameraNotice").hidden')) && (await text('#cameraState')).includes('摄像头已禁用') && (await evaluate('document.getElementById("camera").style.visibility')) !== 'visible',
      `${await text('#cameraNotice')} / ${await text('#cameraState')}`);
    check('U05_index_has_no_photo_upload_controls', (await count('input[type=file]')) === 0, 'UI only exposes camera enrollment as designed');
    await shot('index-initial.png');
    await evaluate(`document.querySelector('.employee-library').scrollIntoView({block:'start'})`); await sleep(200);
    await shot('index-employee-table.png');

    await evaluate(`document.getElementById('employeeNext').click()`);
    await waitText('#employeePagePosition', '第 2 / 2 页');
    check('U06_index_page_2', (await count('#employees tr')) === 2 && (await text('#employees')).includes('E10011') && (await text('#employees')).includes('E20012') && (await evaluate('document.getElementById("employeeNext").disabled')) === true,
      `${await count('#employees tr')} rows, ${await text('#employeePagePosition')}`);
    await evaluate(`document.querySelector('.employee-library').scrollIntoView({block:'start'})`); await sleep(150);
    await shot('index-page2.png');

    await evaluate(`(()=>{const s=document.getElementById('employeeStatus');s.value='inactive';s.dispatchEvent(new Event('change'));})()`);
    await waitText('#employeePageInfo', '共 2 名员工');
    check('U07_index_filter_inactive', (await count('#employees tr')) === 2 && (await text('#employees')).includes('E19901') && (await text('#employees')).includes('E19902'),
      `${await count('#employees tr')} rows, ${await text('#employeePageInfo')}`);
    await evaluate(`window.scrollTo(0,0)`); await sleep(150);
    await shot('index-filter-inactive.png');

    await evaluate(`(()=>{const s=document.getElementById('employeeStatus');s.value='all';s.dispatchEvent(new Event('change'));})()`);
    await waitText('#employeePageInfo', '共 14 名员工');
    await evaluate(`(()=>{document.getElementById('employeePageSize').value='5';document.getElementById('employeePageSizeForm').requestSubmit();})()`);
    await waitFor(async () => (await count('#employees tr')) === 5 && (await text('#employeePagePosition')).includes('第 1 / 3 页'), 10000, 150);
    check('U08_index_page_size_5', (await count('#employees tr')) === 5 && (await text('#employeePagePosition')).includes('第 1 / 3 页'),
      `${await count('#employees tr')} rows, ${await text('#employeePagePosition')}`);

    await evaluate(`document.getElementById('refresh').click()`);
    const notice = await waitText('#notice', '云端模板同步完成');
    check('U09_index_manual_cloud_refresh', notice.includes('云端模板同步完成'), notice);
    await evaluate(`window.scrollTo(0,0)`); await sleep(150);
    await shot('index-refresh-success.png');

    // UI rename end-to-end, then restore through the same API to keep fixture counts stable.
    await evaluate(`(()=>{const s=document.getElementById('employeeStatus');s.value='active';s.dispatchEvent(new Event('change'));})()`);
    await waitText('#employeePageInfo', '共 12 名员工');
    const opened = await evaluate(`(()=>{const row=Array.from(document.querySelectorAll('#employees tr')).find(r=>r.children[0].textContent==='E10001');if(!row)return false;Array.from(row.querySelectorAll('button')).find(b=>b.textContent.includes('编辑编号')).click();return document.getElementById('employeeNumberDialog').open;})()`);
    check('U10_rename_dialog_opens', opened === true, 'edit dialog open=' + opened);
    await evaluate(`(()=>{document.getElementById('newEmployeeNumber').value='E30001';document.getElementById('employeeNumberForm').requestSubmit();})()`);
    const renameNotice = await waitText('#notice', 'E30001');
    check('U11_rename_employee_from_ui', renameNotice.includes('员工编号已改为 E30001'), renameNotice);
    await sleep(800);
    await evaluate(`window.scrollTo(0,0)`); await sleep(150);
    await shot('index-rename-success.png');
    await evaluate(`document.querySelector('.employee-library').scrollIntoView({block:'start'})`); await sleep(200);
    await shot('index-rename-row.png');
    const restore = await fetch(BASE + '/api/employees/number', { method: 'PATCH', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ employeeId: 'E30001', newEmployeeId: 'E10001' }) });
    check('U12_rename_restored_after_test', restore.status === 200, 'restore HTTP ' + restore.status);
    await sleep(500);

    // ---------------- face.html ----------------
    await goto(BASE + '/face.html');
    await sleep(1800);
    check('U13_face_title', (await evaluate('document.title')) === '实时人脸识别', await evaluate('document.title'));
    check('U14_face_camera_closed_message', (await text('#message')).includes('视频已关闭') && !(await evaluate('document.getElementById("cameraNotice").hidden')),
      `${await text('#message')} / ${await text('#cameraNotice')}`);
    check('U15_face_metrics_note_closed', (await text('#cameraState')).includes('摄像头已禁用') && (await text('#cameraState')).includes('预览不限帧'),
      await text('#cameraState'));
    await evaluate(`document.getElementById('fit').click()`);
    check('U16_face_fit_toggle', (await text('#fit')) === '铺满画面' && (await evaluate('document.getElementById("video").dataset.fit')) === 'contain', await text('#fit'));
    await shot('face-fit-contain.png');
    await evaluate(`document.getElementById('fit').click()`);
    check('U17_face_fit_toggle_back', (await text('#fit')) === '完整画面', await text('#fit'));
    await shot('face-initial.png');

    check('U18_no_console_errors', consoleErrors.length === 0, consoleErrors.join(' | ').slice(0, 500));
    check('U19_no_page_exceptions', exceptions.length === 0, exceptions.join(' | ').slice(0, 500));
    check('U20_no_unexpected_4xx_5xx_api', badResponses.length === 0, badResponses.join(' | '));
    const flowChecks = checks.filter(c => /U0[1-9]|U1[0-2]/.test(c.name)).length;
    check('U21_employee_flow_network_seen', requests.some(r => r.url.includes('/api/employees/page')) && requests.some(r => r.url.includes('/gallery/refresh')), `${requests.length} API responses observed`);

    fs.writeFileSync(path.join(OUT, 'ui-results.json'), JSON.stringify({ base: BASE, browser: version.Browser, userAgent: version['User-Agent'], total: checks.length, passed: checks.filter(c => c.ok).length, failed: checks.filter(c => !c.ok).length, checks, consoleErrors, exceptions, badResponses, apiRequests: requests }, null, 2));
    console.log(JSON.stringify({ total: checks.length, passed: checks.filter(c => c.ok).length, failed: checks.filter(c => !c.ok).length }));
  } finally {
    if (chrome && !chrome.killed) chrome.kill();
  }
})().catch(error => { console.error(error); process.exitCode = 1; });
