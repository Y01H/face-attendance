'use strict';
// Real YuNet/SFace model + enrollment flow checks against the local QA instance.
const fs = require('node:fs');
const path = require('node:path');
const BASE = process.env.QA_BASE || 'http://127.0.0.1:18090';
const OUT = path.join(__dirname, 'evidence');
const original = fs.readFileSync(path.join(OUT, 'lena-sample.jpg'));
const brighter = fs.readFileSync(path.join(OUT, 'lena-bright.jpg'));
const results = [];
async function multipart(pathname, fields, image, filename='face.jpg') {
  const form = new FormData();
  for (const [k, v] of Object.entries(fields)) form.append(k, v);
  form.append('file', new Blob([image], { type: 'image/jpeg' }), filename);
  const started = Date.now();
  const r = await fetch(BASE + pathname, { method: 'POST', body: form });
  const text = await r.text();
  let body; try { body = JSON.parse(text); } catch { body = text; }
  return { status: r.status, body, durationMs: Date.now() - started };
}
function record(name, ok, detail, raw) {
  results.push({ name, ok: !!ok, detail, raw });
  console.log((ok ? 'PASS ' : 'FAIL ') + name + ' — ' + detail);
}
(async () => {
  let r = await multipart('/api/face/check', {}, original);
  record('F01_face_detects_before_any_template', r.status === 200 && r.body.faceCount === 1 && r.body.accepted === false && /暂无可用人脸模板/.test(r.body.message || ''),
    `HTTP ${r.status}, faceCount=${r.body.faceCount}, accepted=${r.body.accepted}, message=${r.body.message}`, r.body);

  r = await multipart('/api/enroll/photo', { employeeId: 'QA-FACE', name: '模型样例员工' }, original);
  record('F02_enroll_real_face_photo', r.status === 200 && /已保存/.test(r.body.message || ''), `HTTP ${r.status}, ${r.body.message}`, r.body);

  let page = await (await fetch(BASE + '/api/employees/page?status=all&page=1&size=100')).json();
  let employee = page.items.find(e => e.employeeId === 'QA-FACE');
  record('F03_enrolled_employee_visible_with_template', !!employee && employee.templates === 1 && employee.active === true,
    `employee=${JSON.stringify(employee)}`, employee);

  r = await multipart('/api/face/check', {}, original);
  record('F04_real_model_matches_same_photo', r.status === 200 && r.body.accepted === true && r.body.employeeId === 'QA-FACE' && r.body.similarity >= 0.8,
    `HTTP ${r.status}, accepted=${r.body.accepted}, employeeId=${r.body.employeeId}, similarity=${r.body.similarity}, message=${r.body.message}`, r.body);

  r = await multipart('/api/face/check', {}, brighter, 'face-brighter.jpg');
  record('F05_real_model_matches_brightness_variant', r.status === 200 && r.body.accepted === true && r.body.employeeId === 'QA-FACE' && r.body.similarity >= 0.8,
    `HTTP ${r.status}, accepted=${r.body.accepted}, employeeId=${r.body.employeeId}, similarity=${r.body.similarity}, message=${r.body.message}`, r.body);

  let added = 0;
  for (let i = 0; i < 4; i++) {
    const x = await multipart('/api/enroll/photo', { employeeId: 'QA-FACE', name: '模型样例员工' }, original);
    if (x.status === 200) added++;
  }
  page = await (await fetch(BASE + '/api/employees/page?status=all&page=1&size=100')).json();
  employee = page.items.find(e => e.employeeId === 'QA-FACE');
  record('F06_five_template_limit_accumulates', added === 4 && employee.templates === 5, `added=${added}, templates=${employee && employee.templates}`, employee);

  r = await multipart('/api/enroll/photo', { employeeId: 'QA-FACE', name: '模型样例员工' }, original);
  record('F07_sixth_template_rejected', r.status === 400 && /最多保存 5 个模板/.test(r.body.message || ''), `HTTP ${r.status}, ${r.body.message}`, r.body);

  r = await multipart('/api/enroll/photo', { employeeId: 'QA-FACE2', name: '重叠模板员工' }, original);
  const enrolled2 = r.status === 200;
  r = await multipart('/api/face/check', {}, original);
  record('F08_duplicate_face_is_ambiguous', enrolled2 && r.status === 200 && r.body.accepted === false && /不明确/.test(r.body.message || ''),
    `enroll2=${enrolled2}, HTTP ${r.status}, accepted=${r.body.accepted}, message=${r.body.message}, similarity=${r.body.similarity}, runnerUp=${r.body.runnerUp}`, r.body);

  const del = await fetch(BASE + '/api/employees/QA-FACE2', { method: 'DELETE' });
  r = await multipart('/api/face/check', {}, original);
  record('F09_disable_removes_template_immediately', del.status === 200 && r.status === 200 && r.body.accepted === true && r.body.employeeId === 'QA-FACE',
    `delete=${del.status}, HTTP ${r.status}, accepted=${r.body.accepted}, employeeId=${r.body.employeeId}, message=${r.body.message}`, r.body);

  const passed = results.filter(x => x.ok).length;
  const failed = results.length - passed;
  fs.writeFileSync(path.join(OUT, 'face-results.json'), JSON.stringify({ base: BASE, total: results.length, passed, failed, results }, null, 2));
  console.log(JSON.stringify({ total: results.length, passed, failed }));
  if (failed) process.exitCode = 1;
})().catch(e => { console.error(e); process.exitCode = 1; });
