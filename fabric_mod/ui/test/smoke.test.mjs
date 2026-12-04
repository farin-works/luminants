import test from 'node:test';
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {readFile} from 'node:fs/promises';
import {spawn} from 'node:child_process';

const root=new URL('../dist/',import.meta.url);
const ready={phase:'READY',connection:'CONNECTED',authenticated:true,backendAvailable:true,profileStatus:'READY',
 selectedMode:'sumo',selectedTab:'PLAY',profile:{nickname:'FixturePlayer'},
 ratings:{items:[{modeId:'sumo',elo:1120,matchesPlayed:6,wins:4,losses:2,
  tier:{name:'DEBUTANT',level:-1,calibrating:true,luminant:false}}]},
 settings:{reducedMotion:true},historyStatus:'EMPTY',leaderboardStatus:'EMPTY'};

async function render(snapshot,interaction=''){
 const server=createServer(async(req,res)=>{
  const path=req.url==='/'?'index.html':req.url.slice(1);
  try{
   let body=await readFile(new URL(path,root));
   if(path==='index.html'){
    const fixture=JSON.stringify(snapshot).replaceAll('<','\\u003c');
    const script=`<script>
     window.luminantsQuery=({request,onSuccess})=>{
      const {command}=JSON.parse(request);
      const state=${fixture};
      const result=command==='performance.get'?{minecraftFps:60}:state;
      queueMicrotask(()=>onSuccess(JSON.stringify({ok:true,data:result})));
      return 1;
     };
     window.luminantsCancelQuery=()=>{};
     ${interaction}
     </script>`;
    body=Buffer.from(body.toString().replace('</head>',script+'</head>'));
   }
   const mediaType=path.endsWith('.js')?'text/javascript':path.endsWith('.css')?'text/css':path.endsWith('.svg')?'image/svg+xml':'text/html';
   res.setHeader('Content-Type',mediaType);res.end(body);
  }catch{res.statusCode=404;res.end();}
 });
 await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
 try{
  const child=spawn(process.env.CHROME_BIN??'google-chrome-stable',[
   '--headless','--disable-gpu','--no-first-run','--no-default-browser-check','--disable-dev-shm-usage','--no-sandbox',
   '--virtual-time-budget=7000','--dump-dom','--window-size=1280,720',
   'http://127.0.0.1:'+server.address().port+'/',
  ],{stdio:['ignore','pipe','ignore']});
  let html='';child.stdout.on('data',data=>html+=data);
  const code=await new Promise((resolve,reject)=>{child.on('error',reject);child.on('close',resolve);});
  assert.equal(code,0);
  return html.replace(/<script(?:\s[^>]*)?>[\s\S]*?<\/script>/g,'');
 }finally{server.close();}
}

test('production lobby unlocks only with a verified Java session',async()=>{
 const html=await render(ready);
 assert.match(html,/data-startup="ready"/);
 assert.match(html,/class="lobby-surface is-visible"/);
 assert.match(html,/FixturePlayer/);
 assert.match(html,/1120/);
 assert.match(html,/6 \/ 10/);
 assert.match(html,/66.7%/);
 assert.match(html,/class="footer-find" title="Матчмейкинг пока недоступен" disabled=""/);
 assert.match(html,/MATCH HISTORY/);
 assert.doesNotMatch(html,/Дебютант|DEBUTANT/);
 assert.doesNotMatch(html,/DEVELOPER PREVIEW/);
});

test('READY without verified profile leaves the lobby inaccessible',async()=>{
 const html=await render({...ready,authenticated:false,profileStatus:'LOADING'});
 assert.doesNotMatch(html,/data-startup="ready"/);
 assert.doesNotMatch(html,/class="lobby-surface is-visible"/);
 assert.match(html,/class="lobby-surface" inert="" aria-hidden="true"/);
});

test('backend outage keeps local settings available without an auth bypass',async()=>{
 const offline={...ready,phase:'ERROR',connection:'ERROR',authenticated:false,backendAvailable:false,
  error:{code:'BACKEND_UNAVAILABLE',message:'Platform temporarily offline'}};
 const html=await render(offline,`setTimeout(()=>{
  document.querySelector('header nav button:last-child')?.click();
 },1200);`);
 assert.match(html,/Настройки сохранены|Параметры Minecraft и интерфейса Luminants/);
 assert.match(html,/Платформа временно недоступна/);
 assert.doesNotMatch(html,/Ошибка авторизации/);
});
