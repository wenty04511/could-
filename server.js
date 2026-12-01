'use strict';
const http = require('node:http');
const fs = require('node:fs');
const fsp = require('node:fs/promises');
const path = require('node:path');
const os = require('node:os');
const crypto = require('node:crypto');

const ROOT = __dirname;
const DATA = path.join(ROOT, 'data');
const STATE = path.join(DATA, 'state.json');
const HOST = '127.0.0.1';
const PORT = Number(process.env.PORT || 4317);
let tasks = [];
let settings = {directory:path.join(os.homedir(), 'Downloads'), concurrency:3};
const active = new Map();
let saveChain = Promise.resolve();

const stamp = () => new Date().toISOString();
const makeId = () => crypto.randomUUID();
const safeName = value => String(value || 'download').replace(/[\\/:*?"<>|\u0000-\u001f]/g, '_').replace(/[. ]+$/g, '').trim().slice(0, 180) || 'download';

async function persist() {
  const data = JSON.stringify({tasks, settings}, null, 2);
  saveChain = saveChain.then(async () => {
    await fsp.mkdir(DATA, {recursive:true});
    const tmp = STATE + '.tmp';
    await fsp.writeFile(tmp, data, 'utf8');
    await fsp.rename(tmp, STATE);
  }).catch(err => console.error('State save failed:', err.message));
  return saveChain;
}
async function restore() {
  try {
    const saved = JSON.parse(await fsp.readFile(STATE, 'utf8'));
    if (Array.isArray(saved.tasks)) tasks = saved.tasks;
    if (saved.settings) settings = {
      directory:typeof saved.settings.directory === 'string' ? saved.settings.directory : settings.directory,
      concurrency:Math.max(1, Math.min(8, Number(saved.settings.concurrency) || 3))
    };
  } catch (err) { if (err.code !== 'ENOENT') console.error('State restore failed:', err.message); }
  for (const task of tasks) if (task.status === 'downloading') { task.status = 'queued'; task.note = '服务重启后已回到队列'; }
  await persist();
}
function exposed(task) { const {url, ...rest} = task; return {...rest, hasUrl:Boolean(url)}; }
function snapshot() { return {tasks:tasks.map(exposed), settings:{...settings}, active:active.size}; }
function json(res, code, value) {
  const body = JSON.stringify(value);
  res.writeHead(code, {'Content-Type':'application/json; charset=utf-8','Cache-Control':'no-store','Content-Length':Buffer.byteLength(body)});
  res.end(body);
}
async function readBody(req) {
  const parts=[]; let length=0;
  for await (const part of req) { length+=part.length; if(length>1048576) throw new Error('请求过大'); parts.push(part); }
  return JSON.parse(Buffer.concat(parts).toString('utf8') || '{}');
}
function validUrl(text) {
  try { const u=new URL(text); return ['http:','https:'].includes(u.protocol); } catch { return false; }
}
function guessedName(raw) {
  try { return decodeURIComponent(new URL(raw).pathname.split('/').filter(Boolean).pop() || 'download'); } catch { return 'download'; }
}
function headerName(value) {
  if(!value) return '';
  const star=value.match(/filename\*=UTF-8''([^;]+)/i);
  if(star) { try { return decodeURIComponent(star[1].replace(/["']/g,'')); } catch {} }
  const plain=value.match(/filename="?([^";]+)"?/i);
  return plain ? plain[1] : '';
}
async function freePath(directory, filename) {
  await fsp.mkdir(directory,{recursive:true});
  const ext=path.extname(filename), base=path.basename(filename,ext);
  let target=path.join(directory,filename), n=1;
  while(true) {
    try { await fsp.access(target); target=path.join(directory,base+' ('+n+++')'+ext); }
    catch(err) { if(err.code==='ENOENT') return target; throw err; }
  }
}
function schedule() {
  while(active.size < settings.concurrency) {
    const task=tasks.find(x=>x.status==='queued');
    if(!task) break;
    const controller=new AbortController();
    active.set(task.id,controller);
    transfer(task,controller).finally(()=>{ active.delete(task.id); persist(); schedule(); });
  }
}
async function transfer(task, controller) {
  task.status='downloading'; task.note=''; task.speed=0; task.updatedAt=stamp(); await persist();
  for(let attempt=1;attempt<=3;attempt++) {
    task.attempt=attempt;
    try {
      await fsp.mkdir(task.directory || settings.directory,{recursive:true});
      if(!task.filePath) {
        task.filename=safeName(task.filename || guessedName(task.url));
        task.filePath=await freePath(task.directory || settings.directory,task.filename);
        task.partPath=task.filePath+'.download-part';
      }
      let offset=0;
      try { offset=(await fsp.stat(task.partPath)).size; } catch {}
      const headers=offset ? {Range:'bytes='+offset+'-'} : {};
      const response=await fetch(task.url,{headers,signal:controller.signal,redirect:'follow'});
      if(!response.ok && response.status!==206) {
        const error=new Error('服务器返回 HTTP '+response.status);
        error.retryable=response.status===429 || response.status>=500;
        throw error;
      }
      const append=offset>0 && response.status===206;
      if(offset>0 && !append) offset=0;
      if(!task.customFilename && !task.filePath) {
        const serverName=headerName(response.headers.get('content-disposition'));
        if(serverName) task.filename=safeName(serverName);
      }
      const cr=response.headers.get('content-range');
      const match=cr && cr.match(/\/(\d+)$/);
      const contentLength=Number(response.headers.get('content-length'));
      task.totalBytes=match ? Number(match[1]) : Number.isFinite(contentLength) ? contentLength+offset : null;
      task.downloadedBytes=offset;
      const out=fs.createWriteStream(task.partPath,{flags:append?'a':'w'});
      const reader=response.body && response.body.getReader();
      if(!reader) throw new Error('服务器没有返回文件内容');
      let mark=Date.now(), last=offset, samples=[];
      try {
        while(true) {
          if(controller.signal.aborted) throw new DOMException('paused','AbortError');
          const result=await reader.read();
          if(result.done) break;
          const chunk=Buffer.from(result.value);
          if(!out.write(chunk)) await new Promise((resolve,reject)=>{out.once('drain',resolve);out.once('error',reject)});
          task.downloadedBytes+=chunk.length;
          const current=Date.now();
          if(current-mark>=350) {
            samples.push((task.downloadedBytes-last)*1000/(current-mark));
            if(samples.length>5) samples.shift();
            task.speed=Math.round(samples.reduce((a,b)=>a+b,0)/samples.length);
            mark=current; last=task.downloadedBytes; task.updatedAt=stamp();
          }
        }
      } finally {
        await new Promise(resolve=>{out.end(resolve);out.once('error',resolve)});
      }
      if(controller.signal.aborted) throw new DOMException('paused','AbortError');
      await fsp.rename(task.partPath,task.filePath);
      task.status='completed'; task.completedAt=stamp(); task.speed=0;
      task.note='下载完成'; task.downloadedBytes=task.totalBytes ?? task.downloadedBytes; return;
    } catch(err) {
      if(controller.signal.aborted || err.name==='AbortError') {
        task.status=task.cancelRequested?'cancelled':'paused';
        task.note=task.cancelRequested?'已取消，临时文件保留':'已暂停，可继续下载';
        task.speed=0; return;
      }
      if(err.retryable!==false && attempt<3) {
        task.note='连接中断，准备重试（'+attempt+'/3）'; task.speed=0; await persist();
        await new Promise(resolve=>setTimeout(resolve,500*attempt));
        if(controller.signal.aborted) {
          task.status=task.cancelRequested?'cancelled':'paused';
          task.note=task.cancelRequested?'已取消，临时文件保留':'已暂停'; return;
        }
        continue;
      }
      task.status='failed'; task.failedAt=stamp(); task.note=err.message || '下载失败'; task.speed=0; return;
    }
  }
}
function staticFile(res, name, type) {
  fs.readFile(path.join(ROOT,name),(err,body)=>err?json(res,404,{error:'找不到页面'}):(
    res.writeHead(200,{'Content-Type':type,'Cache-Control':'no-store','Content-Length':body.length}),res.end(body)
  ));
}
const server=http.createServer(async(req,res)=>{
  const url=new URL(req.url,'http://'+HOST+':'+PORT);
  if(req.method==='GET'&&url.pathname==='/api/state') return json(res,200,snapshot());
  if(req.method==='GET'&&url.pathname==='/') return staticFile(res,'index.html','text/html; charset=utf-8');
  if(req.method==='GET'&&url.pathname==='/app.js') return staticFile(res,'app.js','text/javascript; charset=utf-8');
  if(req.method==='GET'&&url.pathname==='/styles.css') return staticFile(res,'styles.css','text/css; charset=utf-8');
  try {
    if(req.method==='POST'&&url.pathname==='/api/tasks') {
      const input=await readBody(req);
      const urls=(Array.isArray(input.urls)?input.urls:[input.url]).map(x=>String(x||'').trim()).filter(validUrl);
      if(!urls.length) return json(res,400,{error:'请提供有效的 HTTP 或 HTTPS 链接'});
      const added=urls.map(raw=>{
        const given=urls.length===1&&input.filename?safeName(input.filename):'';
        const task={id:makeId(),url:raw,filename:given||safeName(guessedName(raw)),customFilename:Boolean(given),
          directory:'',filePath:'',partPath:'',status:'queued',totalBytes:null,downloadedBytes:0,speed:0,attempt:0,
          createdAt:stamp(),note:'已加入队列',cancelRequested:false};
        tasks.unshift(task); return exposed(task);
      });
      await persist(); schedule(); return json(res,201,{tasks:added});
    }
    if(req.method==='PUT'&&url.pathname==='/api/settings') {
      const input=await readBody(req);
      if(typeof input.directory==='string'&&input.directory.trim()) settings.directory=path.resolve(input.directory.trim());
      if(input.concurrency!==undefined) settings.concurrency=Math.max(1,Math.min(8,Number(input.concurrency)||3));
      await fsp.mkdir(settings.directory,{recursive:true}); await persist(); schedule();
      return json(res,200,{settings});
    }
    if(req.method==='POST'&&url.pathname==='/api/tasks/bulk') {
      const input=await readBody(req), ids=new Set(input.ids||[]);
      for(const task of tasks) if(ids.has(task.id)) {
        if(input.action==='pause'&&task.status==='downloading') active.get(task.id)?.abort();
        else if(input.action==='pause'&&task.status==='queued'){task.status='paused';task.note='已暂停';}
        else if(input.action==='resume'&&['paused','failed','cancelled'].includes(task.status)){task.cancelRequested=false;task.status='queued';task.note='已重新加入队列';}
      }
      await persist(); schedule(); return json(res,200,{ok:true});
    }
    const action=url.pathname.match(/^\/api\/tasks\/([\w-]+)\/(pause|resume|retry|cancel)$/);
    if(req.method==='POST'&&action) {
      const task=tasks.find(x=>x.id===action[1]); if(!task)return json(res,404,{error:'找不到任务'});
      if(action[2]==='pause'&&task.status==='downloading') active.get(task.id)?.abort();
      if(action[2]==='resume'&&['paused','failed','cancelled'].includes(task.status)){task.cancelRequested=false;task.status='queued';task.note='已重新加入队列';}
      if(action[2]==='retry'&&['failed','cancelled'].includes(task.status)){task.cancelRequested=false;task.status='queued';task.note='正在重试';}
      if(action[2]==='cancel'&&['downloading','queued','paused'].includes(task.status)) {
        task.cancelRequested=true;
        if(task.status==='downloading') active.get(task.id)?.abort();
        else {task.status='cancelled';task.note='已取消，临时文件保留';}
      }
      await persist(); schedule(); return json(res,200,{task:exposed(task)});
    }
    if(req.method==='DELETE'&&url.pathname==='/api/tasks') {
      tasks=tasks.filter(x=>!['completed','failed','cancelled'].includes(x.status));
      await persist(); return json(res,200,{ok:true});
    }
    if(req.method==='DELETE'&&url.pathname.startsWith('/api/tasks/')) {
      const id=url.pathname.split('/').pop(), task=tasks.find(x=>x.id===id);
      if(!task)return json(res,404,{error:'找不到任务'});
      if(task.status==='downloading'||task.status==='queued')return json(res,409,{error:'请先暂停或取消任务'});
      tasks=tasks.filter(x=>x.id!==id); await persist(); return json(res,200,{ok:true});
    }
  } catch(err) { console.error(err); return json(res,400,{error:err.message||'操作失败'}); }
  return json(res,404,{error:'没有此接口'});
});
restore().then(()=>server.listen(PORT,HOST,()=>console.log('Download Station: http://'+HOST+':'+PORT)));
setInterval(()=>persist(),1500).unref();
process.on('SIGINT',async()=>{for(const controller of active.values())controller.abort();await persist();server.close(()=>process.exit(0));});
