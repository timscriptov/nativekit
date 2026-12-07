import {createServer} from 'node:http';
import {readFile,mkdtemp,rm,writeFile} from 'node:fs/promises';
import {spawn,execFile} from 'node:child_process';
import {resolve,dirname,join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {tmpdir} from 'node:os';
const root=dirname(fileURLToPath(import.meta.url));
const args=process.argv.slice(2);
const assets=resolve(args[0]);const backend=Number(args[1]||0);const output=resolve(args[2]||'browser-result.json');
const timeout=120000;
const headed=args.includes('--headed');
const pause=ms=>new Promise(resolve=>setTimeout(resolve,ms));
const server=createServer(async(req,res)=>{
 try {
  const path=new URL(req.url,'http://localhost').pathname;
  const file=path==='/assets/renderer.js'?join(assets,'renderer.js'):
    path==='/assets/renderer_bg.wasm'?join(assets,'renderer_bg.wasm'):
    path==='/test.mjs'?join(root,'test.mjs'):path==='/'?join(root,'index.html'):null;
  if(path==='/favicon.ico'){res.writeHead(204);res.end();return}
  if(!file){res.writeHead(404);res.end();return}
  res.setHeader('content-type',file.endsWith('.wasm')?'application/wasm':file.endsWith('.mjs')||file.endsWith('.js')?'text/javascript':'text/html');
  res.end(await readFile(file));
 } catch(error){res.writeHead(500);res.end(String(error))}
});
await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
const profile=await mkdtemp(join(tmpdir(),'nativekit-wgpu-'));
const flags=[...(headed?['--window-size=800,600','--window-position=0,0']:['--headless=new']),'--no-sandbox','--disable-dev-shm-usage','--remote-debugging-port=0',`--user-data-dir=${profile}`,
 '--enable-unsafe-webgpu','--enable-unsafe-swiftshader','--use-angle=vulkan','--enable-features=Vulkan','--use-vulkan=swiftshader','--disable-vulkan-surface','--no-first-run','--no-default-browser-check','about:blank'];
const browser=spawn(process.env.CHROME_BIN||'/usr/bin/google-chrome',flags,{env:process.env,stdio:['ignore','ignore','pipe']});
let stderr='';browser.stderr.on('data',data=>{stderr=(stderr+data).slice(-20000)});
let socket;const events=[];
try {
 let port;const deadline=Date.now()+timeout;
 while(!port&&Date.now()<deadline) {
  if(browser.exitCode!==null)throw new Error(`Chrome exited ${browser.exitCode}: ${stderr}`);
  try {port=(await readFile(join(profile,'DevToolsActivePort'),'utf8')).split('\n')[0]}catch{await pause(100)}
 }
 if(!port)throw new Error('Chrome startup timed out');
 const targets=await (await fetch(`http://127.0.0.1:${port}/json/list`)).json();
 socket=new WebSocket(targets.find(target=>target.type==='page').webSocketDebuggerUrl);
 await new Promise((resolve,reject)=>{socket.onopen=resolve;socket.onerror=reject});
 let sequence=0;const requests=new Map();
 socket.onmessage=event=>{
  const data=JSON.parse(event.data);
  if(data.id){const pending=requests.get(data.id);if(pending){requests.delete(data.id);data.error?pending.reject(new Error(JSON.stringify(data.error))):pending.resolve(data.result)}}
  else if(['Runtime.exceptionThrown','Log.entryAdded'].includes(data.method))events.push(data);
 };
 const call=(method,params={})=>new Promise((resolve,reject)=>{const id=++sequence;requests.set(id,{resolve,reject});socket.send(JSON.stringify({id,method,params}))});
 await call('Runtime.enable');await call('Log.enable');await call('Page.enable');
 let gpu=null;
 if(args.includes('--without-webgpu'))await call('Page.addScriptToEvaluateOnNewDocument',{
  source:"Object.defineProperty(navigator,'gpu',{value:undefined,configurable:true})"});
 await call('Page.navigate',{url:`http://127.0.0.1:${server.address().port}/?backend=${backend}`});
 let result;
 while(Date.now()<deadline) {
  const evaluation=await call('Runtime.evaluate',{expression:'JSON.stringify(window.nativekitResult || null)',returnByValue:true});
  if(evaluation.result.value)result=JSON.parse(evaluation.result.value);
  if(result?.presentationPending) {
   const screenshot=await call('Page.captureScreenshot',{format:'png'});
   const path=output.replace(/\.json$/,'.png');await writeFile(path,Buffer.from(screenshot.data,'base64'));
   const pixels=JSON.parse(await new Promise((resolve,reject)=>execFile('python3',['-c',"from PIL import Image; import sys,json; image=Image.open(sys.argv[1]).convert('RGBA'); print(json.dumps([image.getpixel((16,16)),image.getpixel((48,48))]))",path],(error,stdout)=>error?reject(error):resolve(stdout))));
   if(pixels.some((pixel,index)=>pixel.some((value,channel)=>Math.abs(value-[[170,187,204,255],[18,52,86,255]][index][channel])>1)))throw new Error('Canvas screenshot mismatch: '+JSON.stringify(pixels));
   await call('Runtime.evaluate',{expression:'window.completePresentationCheck()'});
  }
  if(result?.done)break;
  await pause(100);
 }
 if(!result?.done)throw new Error(`Browser tests timed out: ${JSON.stringify(result)}`);
 if(!args.includes('--without-webgpu')){const info=await call('Runtime.evaluate',{expression: "(async()=>{const adapter=await navigator.gpu?.requestAdapter();const i=adapter?.info;return i?{vendor:i.vendor,architecture:i.architecture,device:i.device,description:i.description}:null})()",awaitPromise:true,returnByValue:true});gpu=info.result.value || null}
 const receipt={...result,requestedBackend:backend,webgpuUnavailable:args.includes('--without-webgpu'),chromeFlags:flags.filter(flag=>!flag.startsWith('--user-data-dir')),events,gpu};
 await writeFile(output,JSON.stringify(receipt,null,2)+'\n');
 console.log(JSON.stringify(receipt,null,2));
 if(result.errors.length)process.exitCode=1;
} catch(error){
 await writeFile(output,JSON.stringify({error:String(error.stack||error),stderr,events},null,2)+'\n');
 console.error(error,stderr);process.exitCode=1;
} finally {
 socket?.close();browser.kill('SIGTERM');
 await Promise.race([new Promise(resolve=>browser.once('exit',resolve)),pause(5000)]);
 if(browser.exitCode===null){browser.kill('SIGKILL');await new Promise(resolve=>browser.once('exit',resolve))}
 server.closeAllConnections();await new Promise(resolve=>server.close(resolve));await rm(profile,{recursive:true,force:true});
}
