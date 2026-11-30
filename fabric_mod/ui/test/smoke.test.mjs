import test from 'node:test';
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {readFile} from 'node:fs/promises';
import {spawn} from 'node:child_process';
import {join} from 'node:path';
const root=new URL('../dist/',import.meta.url);
test('production UI renders Java snapshot and disables matchmaking',async()=>{
 const snapshot={phase:'READY',connection:'CONNECTED',backendAvailable:true,selectedMode:'sumo',selectedTab:'PLAY',profile:{nickname:'FixturePlayer'},ratings:{items:[{modeId:'sumo',elo:1120,matchesPlayed:6,wins:4,losses:2,tier:{name:'DEBUTANT',level:-1,calibrating:true,luminant:false}}]},settings:{reducedMotion:true},historyStatus:'EMPTY',leaderboardStatus:'EMPTY'};
 const server=createServer(async(req,res)=>{
  if(req.url==='/api/state'){res.setHeader('Content-Type','application/json');res.end(JSON.stringify(snapshot));return;}
  const path=req.url==='/'?'index.html':req.url.slice(1);
  try{const body=await readFile(new URL(path,root));res.setHeader('Content-Type',path.endsWith('.js')?'text/javascript':path.endsWith('.css')?'text/css':path.endsWith('.jpg')?'image/jpeg':'text/html');res.end(body);}catch{res.statusCode=404;res.end();}
 });
 await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
 try{
  const child=spawn(process.env.CHROME_BIN??'google-chrome-stable',['--headless','--disable-gpu','--no-first-run','--no-default-browser-check','--disable-dev-shm-usage','--no-sandbox','--virtual-time-budget=3500','--dump-dom','--window-size=1280,720','http://127.0.0.1:'+server.address().port+'/'],{stdio:['ignore','pipe','ignore']});
  let html='';child.stdout.on('data',data=>html+=data);
  const code=await new Promise((resolve,reject)=>{child.on('error',reject);child.on('close',resolve);});
  assert.equal(code,0);assert.match(html,/FixturePlayer/);assert.match(html,/1120/);assert.match(html,/6 \/ 10/);assert.match(html,/66.7%/);assert.match(html,/class="footer-find" title="Матчмейкинг пока недоступен" disabled=""/);assert.match(html,/MATCH HISTORY/);assert.doesNotMatch(html,/Дебютант|DEBUTANT/);assert.doesNotMatch(html,/DEVELOPER PREVIEW/);
 }finally{server.close();}
});
