const $=s=>document.querySelector(s);
let state={tasks:[],settings:{},active:0},filter='all';
const selected=new Set();
const statusNames={queued:'排队中',downloading:'下载中',paused:'已暂停',completed:'已完成',failed:'失败',cancelled:'已取消'};
const html=s=>String(s||'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
function bytes(n){if(n==null||!Number.isFinite(Number(n)))return'—';n=Number(n);if(n<1024)return n+' B';const u=['KB','MB','GB','TB'];let i=0;n/=1024;while(n>=1024&&i<u.length-1){n/=1024;i++}return n.toFixed(n>=100?0:n>=10?1:2)+' '+u[i]}
function toast(text,error=false){const el=document.createElement('div');el.className='toast'+(error?' error':'');el.textContent=text;$('#toasts').append(el);setTimeout(()=>el.remove(),2800)}
async function api(url,options={}){const r=await fetch(url,{...options,headers:{'Content-Type':'application/json',...(options.headers||{})}});const data=await r.json().catch(()=>({}));if(!r.ok)throw Error(data.error||'操作失败');return data}
function kind(name){const e=(name||'').split('.').pop().toLowerCase();if(['zip','rar','7z','gz','tar'].includes(e))return['archive','▤'];if(e==='pdf')return['pdf','▤'];if(['jpg','jpeg','png','gif','webp','svg'].includes(e))return['image','▧'];if(['mp4','mov','mkv','webm'].includes(e))return['video','▶'];return['','↓']}
function currentItems(){const q=$('#search').value.toLowerCase().trim();return state.tasks.filter(t=>(filter==='all'||t.status===filter||(filter==='failed'&&['failed','cancelled'].includes(t.status)))&&(!q||[t.filename,t.url,t.note].some(v=>String(v||'').toLowerCase().includes(q))))}
function action(label,glyph,cmd,id,extra=''){return'<button class="action '+extra+'" title="'+label+'" aria-label="'+label+'" data-cmd="'+cmd+'" data-id="'+id+'">'+glyph+'</button>'}
function renderRow(t){
 const [type,glyph]=kind(t.filename),pct=t.totalBytes?Math.min(100,Math.round(t.downloadedBytes/t.totalBytes*100)):null,icon=t.status==='completed'?'done':type;
 let buttons='';
 if(t.status==='downloading')buttons+=action('暂停','Ⅱ','pause',t.id);
 if(['paused','failed','cancelled'].includes(t.status))buttons+=action(t.status==='failed'?'重试':'继续','↻','resume',t.id);
 if(['queued','paused','downloading'].includes(t.status))buttons+=action('取消','×','cancel',t.id,'remove');
 if(['completed','failed','cancelled'].includes(t.status))buttons+=action('移除记录','⌫','remove',t.id,'remove');
 const size=t.totalBytes?bytes(t.downloadedBytes)+' / '+bytes(t.totalBytes):bytes(t.downloadedBytes);
 return'<article class="row"><span class="select"><input type="checkbox" data-select="'+t.id+'" '+(selected.has(t.id)?'checked':'')+' aria-label="选择 '+html(t.filename)+'"></span><div class="file"><span class="file-icon '+icon+'">'+(icon==='done'?'✓':glyph)+'</span><div class="file-meta"><div class="filename" title="'+html(t.filename)+'">'+html(t.filename||'下载文件')+'</div><div class="fileurl" title="'+html(t.url)+'">'+html(t.url)+'</div>'+(pct!==null&&['downloading','paused'].includes(t.status)?'<div class="progress"><span style="width:'+pct+'%"></span></div>':'')+'</div></div><div><span class="status '+t.status+'"><i></i>'+statusNames[t.status]+'</span>'+(t.note?'<div class="substatus">'+html(t.note)+'</div>':'')+'</div><div class="size">'+size+(pct!==null&&t.status==='downloading'?'<small>'+pct+'%</small>':'')+'</div><div class="speed">'+(t.status==='downloading'?bytes(t.speed)+'/s':'—')+'</div><div class="actions">'+buttons+'</div></article>'
}
function render(){
 const items=currentItems();$('#rows').innerHTML=items.map(renderRow).join('');$('#empty').hidden=items.length>0;
 $('#task-count').textContent=items.length+' 个任务';$('#n-all').textContent=state.tasks.length;
 $('#n-active').textContent=state.tasks.filter(x=>x.status==='downloading').length;
 $('#n-queued').textContent=state.tasks.filter(x=>x.status==='queued').length;
 $('#n-done').textContent=state.tasks.filter(x=>x.status==='completed').length;
 $('#n-failed').textContent=state.tasks.filter(x=>['failed','cancelled'].includes(x.status)).length;
 $('#directory').textContent=state.settings.directory||'默认下载目录';
 $('#pause-all').textContent=state.tasks.some(x=>['queued','downloading'].includes(x.status))?'暂停全部':'继续队列';
 const active=document.querySelector('.nav.active');const title=active?.textContent.trim().replace(/\d+$/,'')||'全部任务';
 $('#current-view').textContent=title;
 $('#headline').textContent=filter==='all'?'准备好开始下载了吗？':'查看'+title;
 $('#subline').textContent=filter==='all'?'添加链接，任务会自动进入队列。':'这里显示'+title+'的任务。';
}
async function refresh(){try{state=await api('/api/state');render()}catch(e){toast(e.message,true)}}
$('#add-form').addEventListener('submit',async e=>{e.preventDefault();const urls=$('#urls').value.split(/\r?\n/).map(x=>x.trim()).filter(Boolean);if(!urls.length)return;const btn=e.submitter;btn.disabled=true;try{const result=await api('/api/tasks',{method:'POST',body:JSON.stringify({urls})});$('#urls').value='';filter='all';document.querySelectorAll('.nav').forEach(x=>x.classList.toggle('active',x.dataset.filter==='all'));toast('已添加 '+result.tasks.length+' 个任务');await refresh()}catch(err){toast(err.message,true)}finally{btn.disabled=false}});
document.addEventListener('click',async e=>{
 const nav=e.target.closest('.nav');if(nav){filter=nav.dataset.filter;document.querySelectorAll('.nav').forEach(x=>x.classList.toggle('active',x===nav));render();return}
 const button=e.target.closest('[data-cmd]');if(button){const {cmd,id}=button.dataset;try{if(cmd==='remove')await api('/api/tasks/'+id,{method:'DELETE'});else await api('/api/tasks/'+id+'/'+cmd,{method:'POST',body:'{}'});await refresh()}catch(err){toast(err.message,true)}return}
 if(e.target.id==='settings-open'||e.target.id==='settings-icon'){openSettings();return}
 if(e.target.id==='first-download'){$('#urls').focus();return}
 if(e.target.id==='refresh'){await refresh();return}
 if(e.target.id==='clear-history'){try{await api('/api/tasks',{method:'DELETE'});await refresh();toast('历史记录已清理')}catch(err){toast(err.message,true)}return}
 if(e.target.id==='pause-all'){
   const shouldPause=state.tasks.some(x=>['queued','downloading'].includes(x.status));
   const ids=state.tasks.filter(x=>shouldPause?['queued','downloading'].includes(x.status):['paused','failed','cancelled'].includes(x.status)).map(x=>x.id);
   await api('/api/tasks/bulk',{method:'POST',body:JSON.stringify({action:shouldPause?'pause':'resume',ids})});await refresh();return;
 }
});
$('#rows').addEventListener('change',e=>{const id=e.target.dataset.select;if(id)(e.target.checked?selected.add(id):selected.delete(id))});
$('#search').addEventListener('input',render);
function openSettings(){$('#path').value=state.settings.directory||'';$('#concurrency').value=state.settings.concurrency||3;$('#concurrency-label').value=$('#concurrency').value;$('#settings').showModal()}
$('#concurrency').addEventListener('input',()=>$('#concurrency-label').value=$('#concurrency').value);
$('#settings-cancel').addEventListener('click',()=>$('#settings').close());
$('#settings-form').addEventListener('submit',async e=>{e.preventDefault();try{const out=await api('/api/settings',{method:'PUT',body:JSON.stringify({directory:$('#path').value,concurrency:Number($('#concurrency').value)})});state.settings=out.settings;$('#settings').close();render();toast('设置已保存')}catch(err){toast(err.message,true)}});
document.addEventListener('keydown',e=>{if((e.metaKey||e.ctrlKey)&&e.key==='Enter')$('#urls').focus();if(e.key==='Escape'&&$('#settings').open)$('#settings').close()});
refresh();setInterval(refresh,1200);
