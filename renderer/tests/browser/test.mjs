import init, {WebRenderer, browserAbiVersion} from '/assets/renderer.js';
const result = window.nativekitResult = {done:false, tests:[], errors:[]};
window.addEventListener('unhandledrejection', event => result.errors.push(String(event.reason?.stack || event.reason)));
window.addEventListener('error', event => result.errors.push(event.message));
const assert = (condition, message) => {if (!condition) throw new Error(message)};
function near(actual, expected, message, tolerance=1) {
  assert(actual.length === expected.length && actual.every((value,index) => Math.abs(value-expected[index]) <= tolerance),
    `${message}: ${actual} != ${expected}`);
}
function throws(action, status) {
  try {action()} catch (error) {assert(error.status === status, `status ${error.status}, expected ${status}: ${error}`); return}
  throw new Error(`expected status ${status}`);
}
async function rejects(action, status) {
  try {await action()} catch (error) {assert(error.status === status, `status ${error.status}, expected ${status}: ${error}`); return}
  throw new Error(`expected rejection ${status}`);
}
async function test(name, action) {await action();result.tests.push(name)}
const emptyF = new Float32Array(); const emptyI = new Uint32Array();
function quad(rect, color, mode=0, image=[0,0], clip=null, radius=0, stroke=0) {
  const tint = [(color>>>16&255)/255,(color>>>8&255)/255,(color&255)/255,(color>>>24)/255];
  return {floats:[...rect,...tint,0,0,1,1,radius,stroke,mode,0,...(clip||[0,0,0,0])], ints:[...image,clip?1:0]};
}
function draw(renderer, clear, ...quads) {
  const status = renderer.render(clear, new Float32Array(quads.flatMap(q=>q.floats)),new Uint32Array(quads.flatMap(q=>q.ints)));
  assert(status === 0, `frame status ${status}`);
}
const pixel = (bytes, x, y, width=64) => Array.from(bytes.slice((y*width+x)*4,(y*width+x+1)*4));
try {
  await init();
  assert(browserAbiVersion() === 1, 'browser renderer ABI');
  const backend = Number(new URL(location.href).searchParams.get('backend') || 0);
  let renderer;
  await test('invalid initialization releases canvas reservation', async () => {
    await rejects(()=>WebRenderer.open('target',0,64,1,backend,false),-6);
    await rejects(()=>WebRenderer.open('not-canvas',64,64,1,backend,false),-6);
    await rejects(()=>WebRenderer.open('missing',64,64,1,backend,false),-6);
    await rejects(()=>WebRenderer.open('target',64,64,1,99,false),-6);
    await rejects(()=>WebRenderer.open('target',64,64,1,4,false),-6);
    if (!navigator.gpu) await rejects(()=>WebRenderer.open('target',64,64,1,5,false),-4);
    const attempts=await Promise.allSettled([
      WebRenderer.open('target',64,64,1,backend,false),WebRenderer.open('target',64,64,1,backend,false)]);
    const opened=attempts.filter(attempt=>attempt.status==='fulfilled');
    assert(opened.length===1,'concurrent canvas opens must have one owner');
    assert(attempts.find(attempt=>attempt.status==='rejected')?.reason.status===-6,'concurrent open rejection');
    renderer = opened[0].value;
    result.capabilities = {backend:renderer.backend,name:renderer.adapterName,hardware:renderer.hardwareAccelerated??null,maxTextureSize:renderer.maxTextureSize};
    assert([5,6].includes(renderer.backend),'actual browser backend');
    assert(renderer.hardwareAccelerated == null || typeof renderer.hardwareAccelerated === 'boolean','nullable GPU acceleration');
    if (backend) assert(renderer.backend === backend, 'explicit backend must be respected');
    if (!navigator.gpu) assert(renderer.backend === 6, 'automatic WebGL2 fallback');
    await rejects(()=>WebRenderer.open('target',64,64,1,backend,false),-6);
  });
  await test('shared primitives, alpha, image, glyph atlas and clipping', async () => {
    const bytes = new Uint8Array([200,100,50,128]);
    renderer.upload(17,0xf0000000,1,1,false,bytes); bytes.fill(0);
    renderer.upload(2,0,1,1,true,new Uint8Array([128]));
    draw(renderer,0xff000000,
      quad([0,0,32,32],0x80402010,0,[0,0],[0,0,24,32],6),
      quad([32,0,32,32],0xffffffff,4,[17,0xf0000000]),
      quad([0,32,32,32],0xff00ff00,2,[2,0]),
      quad([32,32,32,32],0xffffff00,1,[0,0],null,6,2));
    const image = await renderer.readPixels();
    near(pixel(image,16,16),[32,16,8,255],'solid');
    near(pixel(image,28,16),[0,0,0,255],'clip');
    near(pixel(image,48,16),[100,50,25,255],'image ownership and 64-bit ID');
    near(pixel(image,16,48),[0,128,0,255],'glyph');
    near(pixel(image,48,48),[0,0,0,255],'stroke interior');
    near(pixel(image,33,48),[255,255,0,255],'stroke edge');
    near(pixel(image,0,0),[0,0,0,255],'rounded corner');
    draw(renderer,0,quad([0,0,64,64],0x80402010));
    near(pixel(await renderer.readPixels(),32,32),[32,16,8,128],'premultiplied alpha');
  });
  await test('canvas presentation preserves color and orientation', async () => {
    renderer.resize(64,64,1);
    draw(renderer,0xff123456,quad([0,0,32,32],0xffaabbcc));
    await renderer.readPixels();
    result.presentationPending=true;
    await new Promise(resolve=>window.completePresentationCheck=resolve);
    result.presentationPending=false;
  });
  await test('glass backdrop uses shared multipass graph at physical scale', async () => {
    renderer.resize(64,64,2);
    draw(renderer,0xff000000,
      quad([0,0,16,32],0xffff0000),quad([16,0,16,32],0xff00ff00),
      quad([8,8,16,16],0x800000ff,3,[0,0],null,2));
    const image = await renderer.readPixels();
    near(pixel(image,0,0),[255,0,0,255],'scaled left');
    near(pixel(image,63,0),[0,255,0,255],'scaled right');
    const middle = pixel(image,32,32);
    assert(middle[0]>20 && middle[1]>20 && middle[2]>80 && middle[3]===255,`glass ${middle}`);
  });
  await test('invalid frames preserve last successful output', async () => {
    const before = await renderer.readPixels();
    throws(()=>renderer.render(0, new Float32Array(19),new Uint32Array(3)),-6);
    const bad=quad([0,0,2,2],0xffffffff,4,[999,0]);
    throws(()=>renderer.render(0,new Float32Array(bad.floats),new Uint32Array(bad.ints)),-6);
    const nan=quad([0,0,2,2],0xffffffff);nan.floats[0]=NaN;
    throws(()=>renderer.render(0,new Float32Array(nan.floats),new Uint32Array(nan.ints)),-6);
    throws(()=>renderer.upload(1,0,2,2,false,new Uint8Array(3)),-6);
    throws(()=>renderer.resize(64,64,NaN),-6);
    const after=await renderer.readPixels();
    assert(after.every((value,index)=>value===before[index]),'failed frame changed output');
  });
  await test('readback snapshot owns rows while rendering and resizing continue', async () => {
    renderer.resize(65,33,1);
    draw(renderer,0xff123456);
    const first = renderer.readPixels();
    draw(renderer,0xff654321);
    const second = renderer.readPixels();
    renderer.resize(17,19,1);
    draw(renderer,0xffaabbcc);
    const [a,b]=await Promise.all([first,second]);
    assert(a.length===65*33*4 && b.length===a.length,'padded row lengths');
    near(pixel(a,64,32,65),[0x12,0x34,0x56,255],'first snapshot');
    near(pixel(b,64,32,65),[0x65,0x43,0x21,255],'second snapshot');
    const c=await renderer.readPixels();assert(c.length===17*19*4,'new size');
    near(pixel(c,16,18,17),[0xaa,0xbb,0xcc,255],'resized output');
  });
  await test('pending readbacks are bounded and release their capacity', async () => {
    const pending=Array.from({length:4},()=>renderer.readPixels());
    throws(()=>renderer.readPixels(),-6);
    await Promise.all(pending);
    assert((await renderer.readPixels()).length===17*19*4,'readback capacity restored');
  });
  await test('suspension and resume', async () => {
    renderer.resize(0,0,1);
    assert(renderer.render(0,emptyF,emptyI)===2,'suspended frame');
    renderer.resize(64,64,1);draw(renderer,0xff00ff00);
    near(pixel(await renderer.readPixels(),32,32),[0,255,0,255],'resumed output');
  });
  await test('independent contexts and closing pending readback', async () => {
    const other=await WebRenderer.open('second',64,64,1,backend,false);
    try {
      draw(other,0xff0000ff);
      const pending=renderer.readPixels();
      // Install a rejection handler before closing to detect leaks without unhandled rejections.
      const closed=rejects(()=>pending,-2);
      renderer.close(); renderer.close();
      await closed;
      throws(()=>renderer.render(0,emptyF,emptyI),-2);
      throws(()=>renderer.readPixels(),-2);
      near(pixel(await other.readPixels(),32,32),[0,0,255,255],'other context survives');
    } finally {other.close();other.free();renderer.free()}
  });
  await test('detached offscreen canvas', async () => {
    const offscreen=await WebRenderer.open(undefined,11,7,1,backend,false);
    try {draw(offscreen,0xff345678);near(pixel(await offscreen.readPixels(),10,6,11),[0x34,0x56,0x78,255],'detached canvas')}
    finally {offscreen.close();offscreen.free()}
  });
  await test('closed canvas can be reopened without retaining its old device', async () => {
    const reopened=await WebRenderer.open('target',64,64,1,backend,false);
    try {draw(reopened,0xff556677);near(pixel(await reopened.readPixels(),32,32),[0x55,0x66,0x77,255],'reopened canvas')}
    finally {reopened.close();reopened.free()}
  });
  if (result.capabilities.backend === 6) await test('WebGL context loss produces a typed failure', async () => {
    const canvas=document.createElement('canvas');canvas.id='loss-test';document.body.appendChild(canvas);
    const lost=await WebRenderer.open(canvas.id,64,64,1,6,false);
    try {
      draw(lost,0xff123456);
      const extension=canvas.getContext('webgl2').getExtension('WEBGL_lose_context');
      assert(extension,'context loss test requires WEBGL_lose_context');
      const event=new Promise(resolve=>canvas.addEventListener('webglcontextlost',resolve,{once:true}));
      extension.loseContext();await event;
      throws(()=>lost.render(0,emptyF,emptyI),-4);
      throws(()=>lost.readPixels(),-4);
    } finally {lost.close();lost.free();canvas.remove()}
  });
} catch(error) {result.errors.push(error?.stack || String(error))}
result.done=true;
document.title=result.errors.length?'FAIL':'PASS';
