'use strict';
// Local functional/API test harness for the face-attendance QA instance.
// Uses only synthetic data in a temporary local MySQL schema.
const fs = require('node:fs');
const path = require('node:path');
const zlib = require('node:zlib');

const BASE = process.env.QA_BASE || 'http://127.0.0.1:18090';
const OUT = process.env.QA_OUT || path.join(__dirname, 'evidence');
fs.mkdirSync(OUT, { recursive: true });

function crc32(buf) {
  let crc = 0xffffffff;
  for (const byte of buf) {
    crc ^= byte;
    for (let k = 0; k < 8; k++) crc = (crc >>> 1) ^ (0xedb88320 & -(crc & 1));
  }
  return (crc ^ 0xffffffff) >>> 0;
}
function pngChunk(type, data) {
  const len = Buffer.alloc(4); len.writeUInt32BE(data.length);
  const body = Buffer.concat([Buffer.from(type, 'ascii'), data]);
  const crc = Buffer.alloc(4); crc.writeUInt32BE(crc32(body));
  return Buffer.concat([len, body, crc]);
}
function blankPng(width = 64, height = 64) {
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(width, 0); ihdr.writeUInt32BE(height, 4);
  ihdr[8] = 8; ihdr[9] = 2; // 8-bit RGB
  const raw = Buffer.alloc((width * 3 + 1) * height, 128);
  for (let y = 0; y < height; y++) raw[y * (width * 3 + 1)] = 0;
  return Buffer.concat([
    Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]),
    pngChunk('IHDR', ihdr),
    pngChunk('IDAT', zlib.deflateSync(raw)),
    pngChunk('IEND', Buffer.alloc(0))
  ]);
}

const results = [];
async function request(name, options, check) {
  const started = Date.now();
  let response, text, body = null, raw;
  try {
    response = await fetch(BASE + options.path, {
      method: options.method || 'GET',
      headers: options.headers,
      body: options.body,
      redirect: 'manual'
    });
    raw = Buffer.from(await response.arrayBuffer());
    text = raw.toString('utf8');
    try { body = JSON.parse(text); } catch {}
  } catch (error) {
    results.push({ name, ok: false, error: String(error), durationMs: Date.now() - started });
    console.log('FAIL', name, String(error));
    return null;
  }
  let detail = '';
  let ok = false;
  try {
    ok = check ? !!check(response, body, text, raw) : true;
    if (!ok) detail = 'check returned false';
  } catch (error) {
    detail = error.message;
  }
  const record = {
    name,
    ok,
    status: response.status,
    durationMs: Date.now() - started,
    contentType: response.headers.get('content-type'),
    response: body ?? text.slice(0, 1000)
  };
  if (detail) record.detail = detail;
  results.push(record);
  const safeName = name.replace(/[^A-Za-z0-9_.-]+/g, '_');
  fs.writeFileSync(path.join(OUT, safeName + '.txt'), text.slice(0, 20000));
  console.log(ok ? 'PASS' : 'FAIL', name, 'HTTP', response.status, record.durationMs + 'ms');
  return { response, body, text, raw, ok };
}
function expectStatus(expected) {
  return (response, body, text) => {
    if (response.status !== expected) throw new Error(`expected HTTP ${expected}, got ${response.status}: ${text.slice(0, 300)}`);
    return true;
  };
}
function expect(condition, message) { if (!condition) throw new Error(message); return true; }

(async () => {
  let state = {};

  await request('T01_api_status', { path: '/api/status' }, (r, b, t) => {
    expectStatus(200)(r, b, t);
    expect(b.camera && b.gallery && b.recognition && b.sync, 'missing status section');
    expect(typeof b.modelVersion === 'string' && b.modelVersion.length > 0, 'missing modelVersion');
    expect(!/password|token|secret|feature-key/i.test(t), 'sensitive configuration leak in status');
    return true;
  });

  await request('T02_gallery_refresh', { path: '/api/gallery/refresh', method: 'POST' }, (r, b) => {
    expectStatus(200)(r, b);
    expect(b.configured === true, 'cloud not configured');
    expect(b.cacheUsable === true, 'cache not usable after refresh');
    expect(b.employees === 14, 'expected 14 fixture employees, got ' + b.employees);
    expect(b.templates === 0, 'expected no templates in fixture');
    return true;
  });

  await request('T03_employees_all', { path: '/api/employees' }, (r, b) => {
    expectStatus(200)(r, b);
    expect(Array.isArray(b) && b.length === 14, 'expected 14 employees');
    expect(b.find(e => e.employeeId === 'E10001' && e.name === '张三' && e.active === true), 'seed employee missing');
    expect(b.every(e => !('encryptedFeature' in e) && !('vector' in e)), 'feature leaked in employee list');
    return true;
  });

  await request('T04_employees_page_active_1', { path: '/api/employees/page?status=active&page=1&size=10' }, (r, b) => {
    expectStatus(200)(r, b);
    expect(b.total === 12 && b.items.length === 10 && b.page === 1 && b.size === 10 && b.totalPages === 2, 'unexpected page metadata');
    expect(b.items[0].employeeId === 'E10001', 'not sorted by employeeId');
    return true;
  });
  await request('T05_employees_page_active_2', { path: '/api/employees/page?status=active&page=2&size=10' }, (r, b) => {
    expectStatus(200)(r, b);
    expect(b.total === 12 && b.items.length === 2 && b.page === 2, 'unexpected page 2');
    expect(b.items.map(e => e.employeeId).join(',') === 'E10011,E10012', 'unexpected page 2 ids');
    return true;
  });
  await request('T06_employees_page_inactive', { path: '/api/employees/page?status=inactive&page=1&size=10' }, (r, b) => {
    expectStatus(200)(r, b);
    expect(b.total === 2 && b.items.length === 2 && b.items.every(e => e.active === false), 'inactive filter mismatch');
    return true;
  });
  await request('T07_employees_page_all_size_100', { path: '/api/employees/page?status=all&page=1&size=100' }, (r, b) => {
    expectStatus(200)(r, b);
    expect(b.total === 14 && b.items.length === 14 && b.totalPages === 1, 'all filter mismatch');
    return true;
  });
  await request('T08_page_number_clamped', { path: '/api/employees/page?status=all&page=999&size=10' }, (r, b) => {
    expectStatus(200)(r, b);
    expect(b.page === 2 && b.items.length === 4, 'page should clamp to last page 2 with 4 items');
    return true;
  });
  for (const [name, q] of [
    ['T09_page_size_101_rejected', 'status=all&page=1&size=101'],
    ['T10_page_status_unknown_rejected', 'status=unknown&page=1&size=10'],
    ['T11_page_non_integer_rejected', 'status=active&page=abc&size=10']
  ]) {
    await request(name, { path: '/api/employees/page?' + q }, expectStatus(400));
  }

  await request('T12_rename_conflict_409', {
    path: '/api/employees/number', method: 'PATCH',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ employeeId: 'E10001', newEmployeeId: 'E10002' })
  }, expectStatus(409));
  await request('T13_rename_missing_404', {
    path: '/api/employees/number', method: 'PATCH',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ employeeId: 'E99999', newEmployeeId: 'E30000' })
  }, expectStatus(404));
  await request('T14_rename_invalid_400', {
    path: '/api/employees/number', method: 'PATCH',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ employeeId: 'E10001', newEmployeeId: 'bad id' })
  }, expectStatus(400));
  await request('T15_rename_success', {
    path: '/api/employees/number', method: 'PATCH',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ employeeId: 'E10012', newEmployeeId: 'E20012' })
  }, (r, b) => { expectStatus(200)(r, b); expect(b.employeeId === 'E20012', 'rename response mismatch'); return true; });
  await request('T16_rename_visible_in_cache', { path: '/api/employees/page?status=active&page=2&size=10' }, (r, b) => {
    expectStatus(200)(r, b);
    expect(b.items.some(e => e.employeeId === 'E20012') && !b.items.some(e => e.employeeId === 'E10012'), 'rename not reflected in cache');
    return true;
  });
  await request('T17_disable_employee', { path: '/api/employees/E20012', method: 'DELETE' }, expectStatus(200));
  await request('T18_disable_visible', { path: '/api/employees/page?status=inactive&page=1&size=10' }, (r, b) => {
    expectStatus(200)(r, b);
    const row = b.items.find(e => e.employeeId === 'E20012');
    expect(row && row.active === false && row.templates === 0, 'disabled employee not shown inactive with zero templates');
    return true;
  });
  await request('T19_enable_employee', {
    path: '/api/employees/enable', method: 'PATCH',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ employeeId: 'E20012' })
  }, (r, b) => {
    expectStatus(200)(r, b);
    expect(b.active === true && b.requiresEnrollment === true, 'enable should require re-enrollment');
    return true;
  });
  await request('T20_refresh_after_mutations', { path: '/api/gallery/refresh', method: 'POST' }, (r, b) => {
    expectStatus(200)(r, b);
    expect(b.employees === 14 && b.cacheUsable === true, 'post-mutation refresh count mismatch');
    return true;
  });

  await request('T21_events_empty_list', { path: '/api/events' }, (r, b) => {
    expectStatus(200)(r, b);
    expect(Array.isArray(b), 'events should be an array');
    return true;
  });
  await request('T22_retry_unknown_event', { path: '/api/events/no-such-event/retry', method: 'POST' }, (r, b) => {
    expectStatus(200)(r, b);
    expect(b.updated === 0, 'unknown event retry should update 0 rows');
    return true;
  });

  await request('T23_camera_status', { path: '/api/camera/status' }, (r, b) => {
    expectStatus(200)(r, b);
    expect(b.running === false && typeof b.state === 'string', 'camera should be stopped');
    return true;
  });
  await request('T24_camera_stop', { path: '/api/camera/stop', method: 'POST' }, (r, b) => {
    expectStatus(200)(r, b);
    expect(b.running === false && b.stopping === false, 'stop should be idempotent');
    return true;
  });
  await request('T25_camera_start_disabled_503', { path: '/api/camera/start', method: 'POST' }, (r, b) => {
    expectStatus(503)(r, b);
    expect(String(b.message).includes('摄像头已禁用'), 'unexpected message ' + b.message);
    return true;
  });
  await request('T26_camera_get_rejected_405', { path: '/api/camera/start' }, (r, b) => {
    expectStatus(405)(r, b);
    expect(r.headers.get('allow') === 'POST', 'Allow header should be POST');
    return true;
  });
  await request('T27_camera_frame_503', { path: '/api/camera/frame.jpg' }, expectStatus(503));
  await request('T28_camera_stream_503', { path: '/api/camera/stream.mjpg' }, expectStatus(503));

  await request('T29_recognition_disable', { path: '/api/recognition/false', method: 'POST' }, (r, b) => {
    expectStatus(200)(r, b); expect(b.enabled === false, 'recognition not disabled'); return true;
  });
  await request('T30_recognition_enable', { path: '/api/recognition/true', method: 'POST' }, (r, b) => {
    expectStatus(200)(r, b); expect(b.enabled === true, 'recognition not enabled'); return true;
  });

  await request('T31_enroll_empty_body_400', {
    path: '/api/enroll/camera', method: 'POST', headers: { 'Content-Type': 'application/json' }, body: '{}'
  }, expectStatus(400));
  await request('T32_enroll_valid_request_camera_disabled_503', {
    path: '/api/enroll/camera', method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ employeeId: 'E10001', name: '张三' })
  }, expectStatus(503));

  const invalidForm = new FormData();
  invalidForm.append('employeeId', 'E10001'); invalidForm.append('name', '张三');
  invalidForm.append('file', new Blob([Buffer.from('not an image')], { type: 'image/jpeg' }), 'notimage.jpg');
  await request('T33_enroll_invalid_file_400', { path: '/api/enroll/photo', method: 'POST', body: invalidForm }, (r, b) => {
    expectStatus(400)(r, b);
    expect(String(b.message).includes('JPEG') || String(b.message).includes('图片'), 'unexpected invalid image message');
    return true;
  });

  const png = blankPng();
  const blankForm = new FormData();
  blankForm.append('employeeId', 'QA-BLANK'); blankForm.append('name', '空白图');
  blankForm.append('file', new Blob([png], { type: 'image/png' }), 'blank.png');
  await request('T34_enroll_blank_face_rejected_400', { path: '/api/enroll/photo', method: 'POST', body: blankForm }, (r, b) => {
    expectStatus(400)(r, b);
    expect(String(b.message).length > 0, 'missing face-rejection message');
    return true;
  });

  const checkForm = new FormData();
  checkForm.append('file', new Blob([png], { type: 'image/png' }), 'blank.png');
  await request('T35_face_check_blank_image', { path: '/api/face/check', method: 'POST', body: checkForm }, (r, b) => {
    expectStatus(200)(r, b);
    expect(b.faceCount === 0 && b.accepted === false, 'blank image should not match');
    return true;
  });

  const bigForm = new FormData();
  bigForm.append('employeeId', 'E10001'); bigForm.append('name', '张三');
  bigForm.append('file', new Blob([Buffer.alloc(8 * 1024 * 1024 + 128, 0)], { type: 'image/jpeg' }), 'too-big.jpg');
  await request('T36_enroll_file_over_8mb', { path: '/api/enroll/photo', method: 'POST', body: bigForm }, (r, b, t) => {
    if (![400, 413].includes(r.status)) throw new Error(`expected 400/413 for oversized file, got ${r.status}: ${String(t).slice(0, 200)}`);
    return true;
  });

  await request('T37_malformed_json_patch', {
    path: '/api/employees/number', method: 'PATCH', headers: { 'Content-Type': 'application/json' }, body: '{broken'
  }, (r, b, t) => {
    if (![400, 415].includes(r.status)) throw new Error(`expected 400/415 for malformed JSON, got ${r.status}: ${String(t).slice(0, 200)}`);
    return true;
  });

  await request('T38_unknown_api_path', { path: '/api/no-such-endpoint' }, expectStatus(404));
  await request('T39_removed_login', { path: '/login' }, expectStatus(404));
  await request('T40_removed_csrf', { path: '/api/csrf' }, expectStatus(404));
  await request('T41_config_file_not_web_accessible', { path: '/config/env.ps1' }, (r) => {
    expect([403, 404].includes(r.status), 'config file served with HTTP ' + r.status);
    return true;
  });

  await request('T42_face_live_status', { path: '/api/face/live' }, (r, b) => {
    expectStatus(200)(r, b);
    expect(r.headers.get('cache-control') === 'no-store', 'missing no-store');
    expect(b.camera && b.recognition && typeof b.thirdPartyStatus === 'string' && typeof b.serverTime === 'number', 'live shape mismatch');
    return true;
  });

  await request('T43_cors_evil_origin_read', {
    path: '/api/employees', headers: { Origin: 'http://evil.example' }
  }, (r, b) => {
    expectStatus(200)(r, b);
    expect(r.headers.get('access-control-allow-origin') === 'http://evil.example', 'evil origin not reflected');
    expect(r.headers.get('access-control-allow-credentials') === 'true', 'credentials not allowed');
    return true;
  });
  await request('T44_cors_evil_origin_preflight_delete', {
    path: '/api/employees/E10001', method: 'OPTIONS',
    headers: { Origin: 'http://evil.example', 'Access-Control-Request-Method': 'DELETE', 'Access-Control-Request-Headers': 'content-type' }
  }, (r) => {
    expectStatus(200)(r);
    expect((r.headers.get('access-control-allow-methods') || '').includes('DELETE'), 'DELETE not allowed in preflight');
    return true;
  });

  const staticPaths = ['/', '/index.html', '/face.html', '/app.js', '/face.js', '/preview.js', '/app.css', '/face.css'];
  for (const p of staticPaths) {
    await request('T45_static_' + p.replace(/[^a-z0-9]+/gi, '_'), { path: p }, (r, b, t) => {
      expectStatus(200)(r, b, t);
      expect(String(r.headers.get('content-type')).length > 0, 'missing content-type');
      return true;
    });
  }

  const concurrent = await Promise.all(Array.from({ length: 20 }, () => fetch(BASE + '/api/employees/page?status=all&page=1&size=10').then(async r => ({ status: r.status, json: await r.json() })).catch(e => ({ error: String(e) }))));
  const concurrentOk = concurrent.every(x => x.status === 200 && x.json.total === 14 && x.json.items.length === 10);
  results.push({ name: 'T46_concurrent_20_employee_reads', ok: concurrentOk, detail: concurrentOk ? 'all 20 responses consistent' : JSON.stringify(concurrent.slice(0, 3)) });
  console.log(concurrentOk ? 'PASS' : 'FAIL', 'T46_concurrent_20_employee_reads');

  const passed = results.filter(r => r.ok).length;
  const failed = results.length - passed;
  fs.writeFileSync(path.join(OUT, 'api-results.json'), JSON.stringify({ base: BASE, startedAt: new Date().toISOString(), total: results.length, passed, failed, results }, null, 2));
  console.log(JSON.stringify({ total: results.length, passed, failed }));
  if (failed) process.exitCode = 1;
})();
