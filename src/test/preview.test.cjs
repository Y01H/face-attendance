// 用合成 MJPEG 数据和定时器替身覆盖浏览器播放的边界情况。
const assert=require('node:assert/strict');
const {FrameRate,MjpegParser,Player}=require('../main/resources/static/preview.js');
const jpeg=Buffer.from([255,216,13,10,13,10,123,45,255,217]);
function wire(seq=1,bytes=jpeg){return Buffer.concat([Buffer.from(`--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${bytes.length}\r\nX-Frame-Sequence: ${seq}\r\nX-Captured-At: 123456\r\n\r\n`),bytes,Buffer.from('\r\n')]);}
let tests=0;
function test(name,fn){fn();tests++;console.log('PASS',name);}
test('multipart parser handles every byte boundary and closing delimiter',()=>{
  const packets=[],parser=new MjpegParser(p=>packets.push(p));const bytes=Buffer.concat([wire(1),wire(2),Buffer.from('--frame--\r\n')]);
  for(const byte of bytes)parser.push(new Uint8Array([byte]));
  assert.equal(packets.length,2);assert.deepEqual(Buffer.from(packets[0].bytes),jpeg);assert.equal(packets[1].sequence,2);assert.equal(packets[0].capturedAt,123456);
});
test('multiple packets in one network chunk are parsed independently',()=>{const packets=[];new MjpegParser(p=>packets.push(p)).push(Buffer.concat([wire(11),wire(12),wire(13)]));assert.deepEqual(packets.map(p=>p.sequence),[11,12,13]);});
test('invalid frame length and corrupt JPEG are rejected',()=>{
  assert.throws(()=>new MjpegParser(()=>{}).push(Buffer.from('--frame\r\nContent-Length: 99999999\r\n\r\n')),/长度/);
  assert.throws(()=>new MjpegParser(()=>{}).push(wire(1,Buffer.from([1,2,3,4]))),/JPEG/);
});
test('FPS follows received frames, goes to zero when stalled and exposes long gaps',()=>{
  const meter=new FrameRate();for(let at=0;at<=1000;at+=40)meter.tick(at);assert.equal(meter.value(1000),25);assert.equal(meter.maxGap(1000),40);meter.tick(1300);assert.equal(meter.maxGap(1300),300);assert.equal(meter.value(2401),0);
});
(async()=>{
  const originals={raf:global.requestAnimationFrame,bitmap:global.createImageBitmap,fetch:global.fetch};const raf=[],decoders=[],closed=[],drawn=[];
  global.requestAnimationFrame=fn=>raf.push(fn);global.createImageBitmap=()=>new Promise(resolve=>decoders.push(resolve));
  const clears=[];
  const canvas={width:640,height:480,style:{},getContext:()=>({drawImage:bitmap=>drawn.push(bitmap.id),clearRect:(...args)=>clears.push(args)})};const player=new Player(canvas);player.active=true;
  assert.equal(canvas.style.visibility,'hidden');
  const packet=id=>({bytes:jpeg,sequence:id,capturedAt:Date.now()});const bitmap=id=>({id,width:640,height:480,close:()=>closed.push(id)});
  player.pending=packet(1);player.schedule();const first=raf.shift()();
  player.pending=packet(2);player.schedule();player.pending=packet(3);player.schedule();assert.equal(raf.length,0,'Only one decoder can run');
  decoders.shift()(bitmap(1));await first;assert.deepEqual(drawn,[1]);assert.equal(raf.length,1);
  const next=raf.shift()();decoders.shift()(bitmap(3));await next;assert.deepEqual(drawn,[1,3]);assert.deepEqual(closed,[1,3]);assert.equal(canvas.style.visibility,'visible');
  tests++;console.log('PASS slow decoder keeps one latest pending frame and closes bitmaps');
  player.pending=packet(4);player.schedule();const stale=raf.shift()();player.stop();decoders.shift()(bitmap(4));await stale;assert.deepEqual(drawn,[1,3]);assert(closed.includes(4));
  tests++;console.log('PASS stopping playback prevents stale async decoder from drawing');
  assert.equal(canvas.style.visibility,'hidden');assert.deepEqual(clears.at(-1),[0,0,640,480]);
  assert.equal(player.metrics().displayFps,0);assert.equal(player.metrics().receiveFps,0);
  tests++;console.log('PASS stopping playback clears and hides the last image and resets frame metrics');
  global.fetch=async()=>({status:200,ok:true,headers:{get:()=> 'multipart/x-mixed-replace'},body:{getReader:()=>({read:async()=>({done:true}),cancel:async()=>{},releaseLock:()=>{}})}});
  player.start('/api/camera/stream.mjpg');await new Promise(setImmediate);
  assert.equal(player.active,false);assert.equal(canvas.style.visibility,'hidden');
  player.start('/api/camera/stream.mjpg');await new Promise(setImmediate);assert.equal(player.active,false);
  tests++;console.log('PASS server ending a stream clears the picture and allows a new connection');
  let cleanupEnded=0;
  global.fetch=async()=>({ok:true,headers:{get:()=> 'multipart/x-mixed-replace'},body:{getReader:()=>({read:async()=>({done:true}),cancel:()=>new Promise(()=>{}),releaseLock:()=>{}})}});
  const cleaning=new Player(canvas,{ended:()=>cleanupEnded++});cleaning.start('/api/camera/stream.mjpg');await new Promise(setImmediate);
  assert.equal(cleaning.active,false);assert.equal(cleanupEnded,1);cleaning.start('/api/camera/stream.mjpg');await new Promise(setImmediate);assert.equal(cleanupEnded,2);
  tests++;console.log('PASS a hanging reader cleanup cannot block reconnecting the player');
  let streamError;global.fetch=async()=>({status:403,ok:false});const failed=new Player(canvas,{error:error=>{streamError=error;}});failed.start('/api/camera/stream.mjpg');await new Promise(setImmediate);assert.match(streamError.message,/HTTP 403/);assert.equal(failed.active,false);
  tests++;console.log('PASS failed video request reports the HTTP error and clears playback');
  const timerOriginals={setTimeout:global.setTimeout,clearTimeout:global.clearTimeout};
  const timers=new Map();let timerId=0;
  global.setTimeout=(callback,delay)=>{const id=++timerId;timers.set(id,{callback,delay});return id;};
  global.clearTimeout=id=>timers.delete(id);
  try{
    let ended=0,stalledError;
    global.fetch=()=>new Promise(()=>{});
    const stalled=new Player(canvas,{error:error=>{stalledError=error;},ended:()=>ended++});
    stalled.start('/api/camera/stream.mjpg');
    const timeout=timers.values().next().value;assert.equal(timeout.delay,5000);timeout.callback();
    assert.equal(stalled.active,false);assert.equal(stalled.controller.signal.aborted,true);assert.match(stalledError.message,/正在重连/);assert.equal(ended,1);assert.equal(timers.size,0);
    tests++;console.log('PASS stalled fetch is aborted and marks playback ready for reconnection');
    let reads=0;
    global.fetch=async()=>({ok:true,headers:{get:()=> 'multipart/x-mixed-replace'},body:{getReader:()=>({
      read:()=>++reads===1?Promise.resolve({value:wire(20),done:false}):new Promise(()=>{}),cancel:async()=>{},releaseLock:()=>{}
    })}});
    stalled.start('/api/camera/stream.mjpg');const initialTimer=timerId;await new Promise(setImmediate);
    assert.equal(stalled.active,true);assert(timerId>initialTimer,'A valid JPEG must renew the idle timeout');assert.equal(timers.size,1);
    timeout.callback();assert.equal(stalled.active,true,'An old connection timer cannot abort a replacement stream');
    timers.values().next().value.callback();assert.equal(stalled.active,false);assert.equal(ended,2);assert.equal(timers.size,0);
    tests++;console.log('PASS valid frames renew the watchdog and a stalled response reader can reconnect');
    stalled.start('/api/camera/stream.mjpg');assert.equal(timers.size,1);stalled.stop();assert.equal(timers.size,0);
    tests++;console.log('PASS explicit stop cancels reconnect watchdog and keeps the video cleared');
  }finally{Object.assign(global,timerOriginals);}
  Object.assign(global,{requestAnimationFrame:originals.raf,createImageBitmap:originals.bitmap,fetch:originals.fetch});
  console.log(tests+' preview tests passed');
})().catch(error=>{console.error(error);process.exitCode=1;});
