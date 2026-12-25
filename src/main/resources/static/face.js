'use strict';
// 实时页订阅识别状态和视频流，考勤判定与上报由后端处理。
(() => {
  const $ = id => document.getElementById(id);
  const waiting = '等待确认识别结果';
  let latest = null, inFlight = false, closed = false, retryAt = 0, serverOffset = 0;
  const number = value => (Number(value) || 0).toFixed(1);
  const video = new VideoPreview.Player($('camera'), {
    error: error => { showNotice(error.message); retryAt = Date.now() + 1500; },
    ended: () => { retryAt = Math.max(retryAt, Date.now() + 250); },
    frame: () => { $('cameraNotice').hidden = true; drawBox(); },
    cleared: () => {
      const boxes = $('boxes');
      boxes.getContext('2d').clearRect(0, 0, boxes.width, boxes.height);
      $('identity').textContent = '';
      $('message').dataset.state = 'unknown';
      $('message').textContent = latest?.camera.running === false ? '视频已关闭' : waiting;
      $('attendanceState').textContent = '';
      showNotice('视频已停止，等待开启');
    }
  });

  function showNotice(message) {
    $('cameraNotice').textContent = message;
    $('cameraNotice').hidden = false;
  }

  // 只切换显示方式，避免重连视频流时重复触发考勤。
  $('fit').onclick = () => {
    const showAll = $('video').dataset.fit !== 'contain';
    $('video').dataset.fit = showAll ? 'contain' : 'cover';
    $('fit').textContent = showAll ? '铺满画面' : '完整画面';
  };

  // 全屏需要用户手势。将整个查看器一起放大，保留识别框和考勤状态。
  const viewer = $('viewer');
  document.addEventListener('fullscreenchange', () => {
    $('fullscreenLabel').textContent = document.fullscreenElement === viewer ? '退出全屏' : '全屏';
  });
  async function toggleFullscreen() {
    try {
      if (document.fullscreenElement === viewer) await document.exitFullscreen();
      else await viewer.requestFullscreen();
    } catch {
      $('fullscreenLabel').textContent = '请按 F11';
    }
  }
  $('fullscreen').onclick = toggleFullscreen;
  $('video').ondblclick = toggleFullscreen;

  // 在独立画布叠加检测框，只绘制尺寸匹配且未过期的识别结果。
  function drawBox() {
    const canvas = $('boxes'), camera = $('camera');
    if (canvas.width !== camera.width) canvas.width = camera.width;
    if (canvas.height !== camera.height) canvas.height = camera.height;
    const context = canvas.getContext('2d');
    context.clearRect(0, 0, canvas.width, canvas.height);
    const state = latest?.recognition, result = state?.recognition;
    const now = Date.now() + serverOffset;
    if (!latest?.camera.running || !video.active || !result?.box || now - state.frameAt > 2000 ||
        !latest.camera.lastFrame || now - latest.camera.lastFrame >= 1500) return;
    // The latest camera image and inference result can briefly have different sizes.
    const width = Number(latest.camera.width), height = Number(latest.camera.height);
    if (width !== canvas.width || height !== canvas.height) return;
    context.strokeStyle = $('message').dataset.state === 'error' ? '#ff796e'
      : $('message').dataset.state === 'recognized' ? '#32deb2' : '#f0c268';
    context.lineWidth = Math.max(3, canvas.width / 400);
    context.strokeRect(...result.box);
  }

  // 状态接口更新识别提示及上报状态，视频帧由独立的 MJPEG 连接接收。
  async function update() {
    if (closed || document.hidden || inFlight) return;
    inFlight = true;
    try {
      const response = await fetch('/api/face/live', {cache:'no-store'});
      const type = response.headers.get('Content-Type') || '';
      const status = type.includes('application/json') ? await response.json() : null;
      if (!response.ok || !status) throw Error(status?.message || `识别暂不可用（HTTP ${response.status}）`);
      if (closed || document.hidden) return;
      latest = status;
      const camera = status.camera, recognition = status.recognition, result = recognition.recognition || {};
      // 跨电脑访问时按服务器时钟判断帧是否过期，重连计时仍使用浏览器本地时间。
      const receivedAt = Date.now();
      const now = status.serverTime || receivedAt;
      serverOffset = now - receivedAt;
      const fresh = camera.running === true && camera.lastFrame > 0 && now - camera.lastFrame < 1500;
      const resultFresh = fresh && recognition.frameAt > 0 && now - recognition.frameAt < 2000;
      const showMatch = resultFresh && recognition.attendanceActive && recognition.confirmed && !recognition.enrollmentActive;
      const feedback = showMatch ? recognition.thirdPartyResult : null;
      const idle = !recognition.attendanceActive || (!resultFresh && recognition.thirdPartyResult)
        || recognition.message === '未检测到人脸' || recognition.message === '等待摄像头';
      const message = recognition.enrollmentActive ? '登记中，实时考勤已暂停'
        : feedback?.message || (idle ? waiting : recognition.message || waiting);
      // 第三方 message 只作为文本显示，避免错误信息被浏览器解析为 HTML。
      if ($('message').textContent !== message) $('message').textContent = message;
      $('message').dataset.state = feedback?.state === 'error' ? 'error'
        : showMatch && (!feedback || feedback.state === 'success') ? 'recognized' : 'unknown';
      $('identity').textContent = showMatch && result.employeeId
        ? `${result.employeeName} · ${result.employeeId} · 相似度 ${Number(result.similarity).toFixed(3)}` : '';
      const metrics = video.metrics();
      const attendanceState = $('attendanceState');
      const reportStatus = status.thirdPartyStatus || waiting;
      const attendanceText = !showMatch || reportStatus === waiting ? ''
        : recognition.recognitionOnly ? reportStatus : '考勤上报 · ' + reportStatus;
      if (attendanceState.textContent !== attendanceText) attendanceState.textContent = attendanceText;
      const limit = camera.previewFpsLimit === 0 ? '预览不限帧' : `预览上限 ${camera.previewFpsLimit} FPS`;
      $('cameraState').textContent = `${camera.state} · ${limit} · 采集 ${number(camera.captureFps)} FPS · 编码 ${number(camera.previewFps)} FPS · 接收 ${number(metrics.receiveFps)} FPS · 显示 ${number(metrics.displayFps)} FPS · 识别 ${number(recognition.inferenceMs)} ms`;
      if (fresh) {
        if (!video.active && Date.now() >= retryAt) {
          showNotice('正在接收视频…');
          video.start('/api/face/stream.mjpg?t=' + Date.now());
        }
      } else {
        video.stop(); showNotice(camera.state || '等待摄像头画面');
      }
      drawBox();
    } catch (error) {
      latest = null; video.stop(); drawBox();
      $('identity').textContent = '';
      $('attendanceState').textContent = '';
      $('message').textContent = error.message;
      showNotice(error.message);
    } finally { inFlight = false; }
  }


  // 页面离开时取消轮询和视频连接，浏览器恢复缓存页面后重新初始化。
  const statusTimer = setInterval(update, 400);
  function stop() { closed = true; clearInterval(statusTimer); video.stop(); }
  document.addEventListener('visibilitychange', () => {
    if (document.hidden) video.stop(); else update();
  });
  window.addEventListener('pagehide', stop);
  window.addEventListener('pageshow', event => {
    if (event.persisted) location.reload();
  });
  update();
})();
