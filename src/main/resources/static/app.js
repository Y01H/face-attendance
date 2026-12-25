'use strict';
// 管理页负责查询状态、登记人脸和管理员工。
// 分开记录操作、播放器和状态刷新，避免用户操作或轮询相互重入。
let busy=false,streamRetryAt=0,statusBusy=false;
let pageInactive = false;
let employeePage = 1, employeeTotalPages = 0, employeeRequest = 0, employeesLoading = false;
let employeePageSize = 10;
let editingEmployeeId;
const $=id=>document.getElementById(id);
const video=new VideoPreview.Player($('camera'),{
  error: error => {
    showCameraNotice(error.message);
    streamRetryAt = Date.now() + 1000;
  },
  ended: () => {
    const now = Date.now();
    if (streamRetryAt <= now) showCameraNotice('视频连接已断开，正在重连…');
    streamRetryAt = Math.max(streamRetryAt, now + 250);
  },
  frame:()=>{$('cameraNotice').hidden=true;},
  cleared:()=>{
    const boxes=$('boxes');boxes.getContext('2d').clearRect(0,0,boxes.width,boxes.height);
    $('identity').textContent='';
  }
});
// 统一读取后端 JSON，并把接口错误转成页面可展示的消息。
async function fetchJson(url,options={}){
  const response=await fetch(url,{...options,cache:'no-store'});
  const type=response.headers.get('Content-Type')||'';
  const result=type.includes('application/json')?await response.json():null;
  if(!response.ok){
    throw Error(result?.message||'请求失败（HTTP '+response.status+'）');
  }
  if(!result)throw Error('服务返回了非 JSON 响应，请刷新页面');
  return result;
}
function api(path,options={}){
  return fetchJson('/api'+path,options);
}
// 后台标签页释放预览连接，重新可见时从摄像头的最新状态恢复。
document.addEventListener('visibilitychange',()=>{
  if(document.hidden)video.stop();
  else update();
});
window.addEventListener('pagehide', () => {
  pageInactive = true;
  video.stop();
});
window.addEventListener('pageshow', event => {
  if (event.persisted) {
    pageInactive = false;
    update();
  }
});
function notice(message){$('notice').textContent=message;}
function showCameraNotice(message) {
  const overlay = $('cameraNotice');
  overlay.textContent = message;
  overlay.hidden = false;
}
function textCell(row,value){const td=document.createElement('td');td.textContent=value==null?'—':value;row.appendChild(td);return td;}
function employeeButton(label, action) {
  const button = document.createElement('button');
  button.type = 'button';
  button.textContent = label;
  button.disabled = busy;
  button.onclick = action;
  return button;
}
function time(value){return value?new Date(value).toLocaleString():'尚未同步';}
// 串行执行会修改数据的按钮操作，完成后刷新状态和列表。
async function run(action, showError = notice) {
  if (busy) return;
  busy = true;
  document.querySelectorAll('button').forEach(button => button.disabled = true);
  $('employeeStatus').disabled = true;
  try {
    await action();
    await update();
    await loadEmployees();
  } catch (error) {
    showError(error.message);
  } finally {
    busy = false;
    document.querySelectorAll('button').forEach(button => button.disabled = false);
    $('employeeStatus').disabled = false;
    updateEmployeeNavigation();
  }
}
async function update(){
  if (statusBusy || pageInactive || document.hidden) return;
  statusBusy = true;
  try{
    const status=await api('/status');
    if (pageInactive || document.hidden) return;
    // 分别检查摄像头画面与识别结果的时效，避免在新画面上显示旧信息。
    const fresh=status.camera.running===true&&status.camera.lastFrame>0&&Date.now()-status.camera.lastFrame<1500;
    const resultFresh=fresh&&status.recognition.frameAt>0&&Date.now()-status.recognition.frameAt<2000;
    $('message').textContent=status.camera.running?status.recognition.message:'视频已关闭';const result=status.recognition.recognition;
    $('identity').textContent=resultFresh&&result.employeeId?`${result.employeeName} · ${result.employeeId} · 相似度 ${result.similarity.toFixed(3)}`:'';
    const metrics=video.metrics(),limit=status.camera.previewFpsLimit===0?'预览不限帧':'预览上限 '+status.camera.previewFpsLimit+' FPS';
    $('cameraState').textContent=status.camera.state+' · '+limit+' · 采集 '+(status.camera.captureFps||0).toFixed(1)+' FPS · 编码 '+(status.camera.previewFps||0).toFixed(1)+' FPS · 接收 '+metrics.receiveFps.toFixed(1)+' FPS · 显示 '+metrics.displayFps.toFixed(1)+' FPS · 识别 '+(status.recognition.inferenceMs||0).toFixed(0)+' ms';
    if (fresh) {
      if (!video.active && Date.now() >= streamRetryAt && !document.hidden) {
        showCameraNotice('正在接收视频…');
        video.start('/api/enroll/stream.mjpg?t=' + Date.now());
      }
    } else {
      video.stop();
      showCameraNotice(status.camera.state || '等待摄像头画面');
    }
    $('cloudState').textContent=status.gallery.state+(status.gallery.cacheUsable?' · 缓存可用':' · 暂不可识别');$('cacheTime').textContent=time(status.gallery.lastSync);
    $('templates').textContent=status.gallery.templates+' 个 / '+status.gallery.employees+' 名员工';
    $('cloudSync').textContent=status.sync.cloud;$('remoteSync').textContent=status.sync.thirdPartyEnabled?status.sync.thirdParty:'未启用';
    const canvas=$('boxes'),ctx=canvas.getContext('2d');canvas.width=status.camera.width;canvas.height=status.camera.height;
    if(resultFresh&&video.active&&result.box){const b=result.box;ctx.strokeStyle=result.accepted?'#32deb2':'#f0c268';ctx.lineWidth=3;ctx.strokeRect(...b);}
  } catch (error) {
    video.stop();
    $('message').textContent = '无法读取摄像头状态';
    showCameraNotice(error.message);
  } finally {
    statusBusy = false;
  }
}

// 视频预览独立启动，表单和列表的初始化错误不会阻止状态轮询。
setInterval(update,1000);
update();

function updateEmployeeNavigation() {
  const waiting = busy || employeesLoading;
  $('employeePrev').disabled = waiting || employeePage <= 1;
  $('employeeNext').disabled = waiting || employeePage >= employeeTotalPages;
  $('employeePageSizeApply').disabled = waiting;
  $('employeeJump').disabled = waiting || employeeTotalPages === 0;
  $('employeeJumpPage').disabled = employeeTotalPages === 0;
  $('employeeJumpPage').max = Math.max(1, employeeTotalPages);
}

function editEmployeeNumber(employee) {
  editingEmployeeId = employee.employeeId;
  $('employeeNumberCurrent').textContent = `${employee.name} · 当前编号 ${employee.employeeId}`;
  $('employeeNumberError').textContent = '';
  const field = $('newEmployeeNumber');
  field.value = employee.employeeId;
  $('employeeNumberDialog').showModal();
  field.select();
}

// 员工列表使用独立分页。筛选切换较快时，只展示来自最新请求的结果。
async function loadEmployees(page = employeePage, size = employeePageSize) {
  const sequence = ++employeeRequest;
  employeesLoading = true;
  updateEmployeeNavigation();
  const status = $('employeeStatus').value;
  try {
    const result = await api(`/employees/page?status=${encodeURIComponent(status)}&page=${page}&size=${size}`);
    if (sequence !== employeeRequest) return;
    employeePage = result.page;
    employeePageSize = result.size;
    employeeTotalPages = result.totalPages;
    $('employees').replaceChildren();
    for (const employee of result.items) {
      const row = document.createElement('tr');
      textCell(row, employee.employeeId);
      textCell(row, employee.name);
      textCell(row, employee.templates);
      textCell(row, employee.active ? '启用' : '停用');
      const actions = document.createElement('td');
      actions.className = 'employee-actions';
      actions.appendChild(employeeButton('编辑编号', () => editEmployeeNumber(employee)));
      if (employee.active) {
        const disable = employeeButton('停用并删除模板', () => run(async () => {
          if (!confirm('确认停用 ' + employee.name + ' 并删除其人脸模板？')) return;
          const response = await api('/employees/' + encodeURIComponent(employee.employeeId), {method:'DELETE'});
          notice(response.message);
        }));
        disable.className = 'danger';
        actions.appendChild(disable);
      } else {
        actions.appendChild(employeeButton('重新启用', () => run(async () => {
          const response = await api('/employees/enable', {
            method: 'PATCH',
            headers: {'Content-Type':'application/json'},
            body: JSON.stringify({employeeId:employee.employeeId})
          });
          notice(response.message);
          // 需要补录时帮用户填好信息，同时保留登记表单中已有的输入。
          const idField = $('enrollEmployeeId'), nameField = $('enrollEmployeeName');
          if (response.requiresEnrollment && !idField.value && !nameField.value) {
            idField.value = employee.employeeId;
            nameField.value = employee.name;
            idField.focus();
          }
        })));
      }
      row.appendChild(actions);
      $('employees').appendChild(row);
    }
    const summary = result.total > 0 ? `共 ${result.total} 名员工` : '暂无符合条件的员工';
    const position = result.total > 0 ? `第 ${employeePage} / ${employeeTotalPages} 页` : '—';
    if ($('employeePageInfo').textContent !== summary) $('employeePageInfo').textContent = summary;
    if ($('employeePagePosition').textContent !== position) $('employeePagePosition').textContent = position;
  } catch (error) {
    if (sequence === employeeRequest) {
      $('employeePageInfo').textContent = '员工列表加载失败';
      $('employeePagePosition').textContent = '—';
      notice(error.message);
    }
  } finally {
    if (sequence === employeeRequest) {
      employeesLoading = false;
      updateEmployeeNavigation();
    }
  }
}

$('employeeStatus').onchange = () => {
  employeePage = 1;
  employeeTotalPages = 0;
  $('employeeJumpPage').value = '';
  $('employees').replaceChildren();
  $('employeePageInfo').textContent = '正在加载员工…';
  $('employeePagePosition').textContent = '—';
  return loadEmployees();
};
$('employeePrev').onclick = () => loadEmployees(employeePage - 1);
$('employeeNext').onclick = () => loadEmployees(employeePage + 1);
$('employeePageSizeForm').onsubmit = event => {
  event.preventDefault();
  const size = Number($('employeePageSize').value);
  if (busy || employeesLoading || !Number.isInteger(size) || size < 1 || size > 100) return;
  $('employeeJumpPage').value = '';
  return loadEmployees(1, size);
};
$('employeeJumpForm').onsubmit = event => {
  event.preventDefault();
  const page = Number($('employeeJumpPage').value);
  if (busy || employeesLoading || !Number.isInteger(page) || page < 1 || page > employeeTotalPages) return;
  return loadEmployees(page);
};
$('employeeNumberCancel').onclick = () => $('employeeNumberDialog').close();
$('employeeNumberDialog').oncancel = event => {
  if (busy) event.preventDefault();
};
$('employeeNumberForm').onsubmit = event => {
  event.preventDefault();
  const newEmployeeId = $('newEmployeeNumber').value.trim();
  if (newEmployeeId === editingEmployeeId) {
    $('employeeNumberDialog').close();
    return;
  }
  $('employeeNumberError').textContent = '';
  return run(async () => {
    const response = await api('/employees/number', {
      method: 'PATCH',
      headers: {'Content-Type':'application/json'},
      body: JSON.stringify({employeeId:editingEmployeeId, newEmployeeId})
    });
    $('employeeNumberDialog').close();
    notice(response.message);
  }, message => { $('employeeNumberError').textContent = message; });
};

// 摄像头登记只提交员工编号和姓名。
$('refresh').onclick=()=>run(async()=>{await api('/gallery/refresh',{method:'POST'});notice('云端模板同步完成');});
$('enroll').onsubmit = event => {
  event.preventDefault();
  return run(async () => {
    const data = new FormData(event.target);
    const response = await api('/enroll/camera', {
      method: 'POST',
      headers: {'Content-Type':'application/json'},
      body: JSON.stringify({employeeId:data.get('employeeId'), name:data.get('name')})
    });
    notice(response.message);
  });
};
// 员工列表使用独立的刷新频率。
setInterval(() => { if (!busy && !employeesLoading) loadEmployees(); }, 5000);
loadEmployees();
