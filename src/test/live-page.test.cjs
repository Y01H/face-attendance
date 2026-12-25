// 用模拟 DOM 和播放器验证实时预览、上报提示及员工分页操作。
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');

async function verifyPage(file) {
  const elements = new Map(), timers = [], players = [], requests = [];
  const page = file === 'face.js' ? 'face.html' : 'index.html';
  const html = fs.readFileSync(path.join(__dirname,'../main/resources/static',page),'utf8');
  const pageIds = new Set(Array.from(html.matchAll(/\sid="([^"]+)"/g), match => match[1]));
  const node = () => ({
    width:640, height:480, textContent:'', hidden:false, dataset:{}, clears:0, boxes:0, children:[],
    getContext() { return {clearRect:()=>this.clears++,strokeRect:()=>this.boxes++}; },
    replaceChildren(...children) { this.children = children; },
    appendChild(child) { this.children.push(child); },
    showModal() { this.open = true; },
    close() { this.open = false; },
    select() {},
    focus() {}
  });
  const element = id => {
    if (!elements.has(id)) elements.set(id, node());
    return elements.get(id);
  };
  const now = Date.now();
  const state = {
    camera:{running:false,lastFrame:now,state:'已关闭',width:640,height:480,previewFpsLimit:0},
    recognition:{message:'已识别',frameAt:now,recognitionOnly:false,attendanceActive:true,recognition:{employeeId:'E1',employeeName:'旧结果',accepted:true,similarity:0.9,box:[1,2,3,4]}},
    thirdPartyStatus:'工位编号接口无法连接',
    gallery:{},sync:{counts:{}}
  };
  const employees = [
    {employeeId:'E1',name:'员工甲',active:true,templates:2},
    {employeeId:'E2',name:'员工乙',active:true,templates:1},
    {employeeId:'E3',name:'员工丙',active:false,templates:0}
  ];
  let statusFailure = false;
  element('employeeStatus').value = 'active';
  class Player {
    constructor(canvas, callbacks) {
      this.active=false;this.callbacks=callbacks;this.starts=0;this.stops=0;players.push(this);
      callbacks.cleared?.();
    }
    // 与真实播放器一致，状态轮询期间重复调用 start 不会新建连接。
    start(url) {if (this.active) return;this.active=true;this.starts++;this.url=url;}
    stop() {this.active=false;this.stops++;this.callbacks.cleared?.();}
    metrics() {return {receiveFps:119.5,displayFps:59.5};}
  }
  const listeners = {};
  const context = vm.createContext({
    VideoPreview:{Player}, Date, URL, console,
    document:{hidden:false,getElementById:id=>pageIds.has(id)?element(id):null,createElement:node,
      addEventListener(type,fn) {listeners[type]=fn;},querySelectorAll:()=>[]},
    window:{addEventListener() {}}, location:{href:'http://localhost/',replace() {}},
    setInterval(fn,ms) {timers.push({fn,ms});return timers.length;},clearInterval() {},
    confirm: () => true,
    fetch:async (url, options) => {
      requests.push(url);
      const address = new URL(url, 'http://localhost/');
      if (statusFailure && address.pathname === '/api/status') {
        return {status:503,ok:false,headers:{get:()=> 'application/json'},json:async()=>({message:'状态接口暂不可用'})};
      }
      let data = state;
      if (address.pathname === '/api/employees/page') {
        const filter = address.searchParams.get('status');
        const size = Number(address.searchParams.get('size'));
        const rows = employees.filter(employee => filter === 'all' || employee.active === (filter === 'active'));
        const totalPages = Math.ceil(rows.length / size);
        const page = Math.min(Number(address.searchParams.get('page')), Math.max(1, totalPages));
        const start = (page - 1) * size;
        data = {items:rows.slice(start, start + size),page,size,total:rows.length,totalPages};
      } else if (options?.method === 'PATCH' && address.pathname === '/api/employees/number') {
        const {employeeId,newEmployeeId} = JSON.parse(options.body);
        if (employees.some(employee => employee.employeeId === newEmployeeId)) {
          return {status:409,ok:false,headers:{get:()=> 'application/json'},json:async()=>({message:'新员工编号已被使用'})};
        }
        employees.find(employee => employee.employeeId === employeeId).employeeId = newEmployeeId;
        data = {employeeId:newEmployeeId,message:'员工编号已改为 ' + newEmployeeId};
      } else if (options?.method === 'PATCH' && address.pathname === '/api/employees/enable') {
        const {employeeId} = JSON.parse(options.body);
        const employee = employees.find(item => item.employeeId === employeeId);
        employee.active = true;
        data = {employeeId,active:true,requiresEnrollment:employee.templates === 0,message:'员工已启用，请重新登记人脸后使用识别'};
      } else if (options?.method === 'DELETE') {
        const employee = employees.find(item => address.pathname === '/api/employees/' + item.employeeId);
        employee.active = false;
        employee.templates = 0;
        data = {message:'员工已停用，人脸模板已删除'};
      }
      return {status:200,ok:true,redirected:false,headers:{get:()=> 'application/json'},json:async()=>data};
    }
  });
  vm.runInContext(fs.readFileSync(path.join(__dirname,'../main/resources/static',file),'utf8'),context);
  const settle = () => new Promise(setImmediate);
  await settle();
  assert.match(element('cameraState').textContent,/预览不限帧/);
  assert.match(element('cameraState').textContent,/接收 119.5 FPS/);
  assert.match(element('cameraState').textContent,/显示 59.5 FPS/);
  const player = players[0], poll = timers.find(timer=>timer.ms === (file==='face.js'?400:1000)).fn;
  assert.equal(player.starts,0,'Closed state must override a recent cached timestamp');
  assert(player.stops>0);assert.equal(element('identity').textContent,'');
  assert.equal(element('message').textContent,'视频已关闭');assert.equal(element('cameraNotice').hidden,false);

  state.camera.running=true;state.camera.state='已连接';
  // 模拟访问电脑比摄像头服务器快一分钟，仍需正常显示新帧。
  if (file === 'face.js') {
    assert.match(html, /id="message">等待确认识别结果</);
    state.recognition.message = '未检测到人脸';
    state.serverTime = now - 60000;
    state.camera.lastFrame = state.serverTime - 100;
    state.recognition.frameAt = state.serverTime - 150;
  }
  await poll();await settle();
  assert.equal(player.starts,1);assert.equal(player.active,true);
  if (file === 'face.js') {
    assert.match(player.url, /^\/api\/face\/stream\.mjpg\?/);
    assert.equal(element('message').textContent,'等待确认识别结果');
    assert.equal(element('attendanceState').textContent,'');
    state.recognition.message = '已识别';
    element('fit').onclick();
    assert.equal(element('video').dataset.fit,'contain');
    element('fit').onclick();
    assert.equal(element('video').dataset.fit,'cover');
    element('viewer').requestFullscreen = () => {
      context.document.fullscreenElement = element('viewer');
      listeners.fullscreenchange();
    };
    context.document.exitFullscreen = () => {
      context.document.fullscreenElement = null;
      listeners.fullscreenchange();
    };
    await element('fullscreen').onclick();
    assert.equal(element('fullscreenLabel').textContent,'退出全屏');
    await element('video').ondblclick();
    assert.equal(element('fullscreenLabel').textContent,'全屏');
    assert.equal(player.starts,1,'Changing the view must not restart the attendance stream');
    assert.equal(element('identity').textContent,'', 'Only show an identity after consecutive-frame confirmation');
    state.recognition.confirmed = true;
    await poll();
    assert.match(element('identity').textContent,/E1/);
    assert.equal(element('attendanceState').textContent,'考勤上报 · 工位编号接口无法连接');
    state.recognition.recognitionOnly = true;
    await poll();
    assert.equal(element('attendanceState').textContent,'工位编号接口无法连接');
    state.recognition.message = '识别通过';
    state.recognition.thirdPartyResult = {state:'pending',message:'等待第三方确认'};
    await poll();
    assert.equal(element('message').textContent,'等待第三方确认');
    assert.notEqual(element('message').dataset.state,'recognized');
    const failure = "Parameter 'tenantId' not found. <b>错误</b>";
    state.recognition.thirdPartyResult = {state:'error',message:failure};
    await poll();
    assert.equal(element('message').textContent,failure);
    assert.equal(element('message').dataset.state,'error');
    state.recognition.confirmed = false;
    state.recognition.message = '未检测到人脸';
    await poll();
    assert.equal(element('message').textContent,'等待确认识别结果');
    assert.equal(element('identity').textContent,'');
    state.recognition.confirmed = true;
    state.recognition.thirdPartyResult = {state:'success',message:'已成功识别员工：测试员工'};
    state.thirdPartyStatus = '第三方已确认接收';
    await poll();
    assert.equal(element('message').textContent,'已成功识别员工：测试员工');
    assert.equal(element('message').dataset.state,'recognized');
    assert.equal(element('attendanceState').textContent,'第三方已确认接收');
    state.recognition.frameAt -= 2500;
    await poll();
    assert.equal(element('message').textContent,'等待确认识别结果');
    assert.equal(element('identity').textContent,'');
    assert.doesNotMatch(element('attendanceState').textContent,/第三方已确认接收/);
    state.recognition.frameAt += 2500;
    delete state.recognition.thirdPartyResult;
    state.thirdPartyStatus = '第三方接口未启用';
    await poll();
    assert.match(element('attendanceState').textContent,/第三方接口未启用/);
    state.recognition.attendanceActive = false;
    state.recognition.enrollmentActive = true;
    await poll();
    assert.equal(element('identity').textContent,'');
    assert.equal(element('message').textContent,'登记中，实时考勤已暂停');
    state.recognition.recognitionOnly = false;
  } else {
    assert.match(player.url, /^\/api\/enroll\/stream\.mjpg\?/);
    assert(!requests.some(url=>url.startsWith('/api/face/')));
    assert.match(html, /员工编号<input name="employeeId"/);
    assert.match(html, /<button type="submit">从摄像头登记<\/button>/);
    assert.doesNotMatch(html, /type="file"|上传照片登记|照片识别测试|上传登记时选择/);
    assert.match(html, /<option value="active" selected>启用/);
    assert.doesNotMatch(html, /最近\s*100|id="events"/);
    assert.match(html, /<script src="\/app\.js\?v=[^"]+">/);
    const employeeIds = () => element('employees').children.map(row => row.children[0].textContent);
    assert(requests.includes('/api/employees/page?status=active&page=1&size=10'));
    assert.deepEqual(employeeIds(), ['E1','E2']);
    assert.equal(element('employeeNext').disabled, true);
    const submit = id => element(id).onsubmit({preventDefault() {}});
    element('employeePageSize').value = '1';
    await submit('employeePageSizeForm');
    assert(requests.includes('/api/employees/page?status=active&page=1&size=1'));
    assert.deepEqual(employeeIds(), ['E1']);
    assert.equal(element('employeePrev').disabled, true);
    await element('employeeNext').onclick();
    assert.deepEqual(employeeIds(), ['E2']);
    assert.equal(element('employeeNext').disabled, true);
    const buttons = () => element('employees').children[0].children[4].children;
    assert.equal(buttons()[0].textContent,'编辑编号');
    buttons()[0].onclick();
    assert.equal(element('employeeNumberDialog').open,true);
    assert.equal(element('newEmployeeNumber').value,'E2');
    element('newEmployeeNumber').value = 'E1';
    await element('employeeNumberForm').onsubmit({preventDefault() {}});
    assert.equal(element('employeeNumberError').textContent,'新员工编号已被使用');
    assert.equal(element('employeeNumberDialog').open,true);
    element('newEmployeeNumber').value = 'E29';
    await element('employeeNumberForm').onsubmit({preventDefault() {}});
    assert.deepEqual(employeeIds(), ['E29']);
    assert.equal(element('employees').children[0].children[2].textContent,1);
    assert.equal(element('employeeNumberDialog').open,false);
    const disable = buttons()[1];
    await disable.onclick();
    assert(requests.includes('/api/employees/E29'));
    assert.deepEqual(employeeIds(), ['E1'], 'Removing the last row on page 2 must return to page 1');
    assert.equal(element('employeeNext').disabled, true);
    element('employeeStatus').value = 'inactive';
    await element('employeeStatus').onchange();
    assert(requests.includes('/api/employees/page?status=inactive&page=1&size=1'));
    assert.deepEqual(employeeIds(), ['E29']);
    assert.equal(buttons()[0].textContent,'编辑编号');
    assert.equal(element('employees').children[0].children[2].textContent, 0);
    assert.equal(buttons()[1].textContent,'重新启用');
    await buttons()[1].onclick();
    assert(requests.includes('/api/employees/enable'));
    assert.deepEqual(employeeIds(), ['E3']);
    assert.equal(element('enrollEmployeeId').value,'E29');
    assert.equal(element('enrollEmployeeName').value,'员工乙');
    assert.match(element('notice').textContent,/请重新登记人脸/);
    element('employeeStatus').value = 'active';
    await element('employeeStatus').onchange();
    await element('employeeNext').onclick();
    assert.deepEqual(employeeIds(), ['E29']);

    element('employeeStatus').value = 'all';
    await element('employeeStatus').onchange();
    assert.deepEqual(employeeIds(), ['E1']);
    element('employeeJumpPage').value = '3';
    await submit('employeeJumpForm');
    assert(requests.includes('/api/employees/page?status=all&page=3&size=1'));
    assert.deepEqual(employeeIds(), ['E3']);
    assert.equal(element('employeePageInfo').textContent,'共 3 名员工');
    assert.equal(element('employeePagePosition').textContent,'第 3 / 3 页');
    element('employeePageSize').value = '2';
    await submit('employeePageSizeForm');
    assert(requests.includes('/api/employees/page?status=all&page=1&size=2'));
    assert.deepEqual(employeeIds(), ['E1','E29'], 'Page size changes reset to page 1');
    assert.equal(Number(element('employeeJumpPage').max), 2);
    element('employeeJumpPage').value = '3';
    await submit('employeeJumpForm');
    assert.deepEqual(employeeIds(), ['E1','E29'], 'An out-of-range page is rejected');
    element('employeeJumpPage').value = '2';
    await submit('employeeJumpForm');
    assert(requests.includes('/api/employees/page?status=all&page=2&size=2'));
    assert.deepEqual(employeeIds(), ['E3']);
    assert(!requests.some(url=>url.startsWith('/api/events')));
  }
  assert.equal(element('cameraNotice').hidden,false,'Keep notice until an actual video frame arrives');
  player.callbacks.frame();assert.equal(element('cameraNotice').hidden,true);

  state.camera.running=false;state.camera.state='已关闭';
  const priorClears=element('boxes').clears, priorBoxes=element('boxes').boxes;
  await poll();await settle();
  assert.equal(player.active,false);assert.equal(element('identity').textContent,'');
  assert(element('boxes').clears>priorClears);assert.equal(element('boxes').boxes,priorBoxes);
  assert.equal(element('cameraNotice').hidden,false);
  assert(requests.some(url=>url.includes(file==='face.js'?'/api/face/live':'/api/status')));

  state.camera.running=true;state.camera.state='已连接';
  await poll();await settle();
  assert.equal(player.starts,2,'An external start must resume playback without reloading the page');
  assert(!requests.some(url=>url.includes('/csrf')),'Pages must work without requesting a token');
  if (file === 'app.js') {
    statusFailure = true;
    await poll();
    assert.equal(element('message').textContent,'无法读取摄像头状态');
    assert.equal(element('cameraNotice').textContent,'状态接口暂不可用');
    statusFailure = false;
    await poll();
    assert.equal(player.active,true);
  }
  console.log('PASS',file,'follows camera running state, clears overlays on stop and resumes on start');
}
(async()=>{await verifyPage('face.js');await verifyPage('app.js');})().catch(error=>{console.error(error);process.exitCode=1;});
