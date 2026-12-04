import test from 'node:test';
import assert from 'node:assert/strict';
import {connectionStatus,hasVerifiedLobby,initialStartup,transitionStartup} from '../src/startup.ts';

const verified={phase:'ready',connection:'CONNECTED',authenticated:true,backendAvailable:true,
 profileStatus:'READY',profile:{nickname:'FixturePlayer'}};
const step=(state,type)=>transitionStartup(state,{type});

test('only a verified Java session and profile can unlock the lobby',()=>{
 assert.equal(hasVerifiedLobby(verified),true);
 for(const field of ['authenticated','backendAvailable','profileStatus','profile','connection']){
  const invalid={...verified,[field]:undefined};
  assert.equal(hasVerifiedLobby(invalid),false,field);
  assert.notEqual(connectionStatus(invalid,false,false),'ready',field);
 }
 assert.equal(connectionStatus({...verified,phase:'error'},false,false),'error');
 assert.equal(connectionStatus({...verified,connection:'RECONNECTING'},false,false),'reconnecting');
 assert.equal(connectionStatus(verified,true,false),'error');
});

test('video reveals first; loader awaits both its enter event and verified auth',()=>{
 let state=initialStartup();
 state=transitionStartup(state,{type:'connection',status:'ready'});
 assert.equal(state.stage,'await-video');
 state=step(state,'video-ready');
 assert.equal(state.stage,'revealing');
 state=step(state,'reveal-complete');
 assert.equal(state.stage,'loading');
 assert.equal(state.revealed,true);
 state=step(state,'loading-enter-complete');
 assert.equal(state.stage,'loading','minimum authorization display time must elapse');
 state=step(state,'authorization-minimum-elapsed');
 assert.equal(state.stage,'leaving-loading');
 state=step(state,'loading-exit-complete');
 assert.equal(state.stage,'cinematic');
 assert.equal(state.hasShownLobby,false,'cinematic must finish before showing lobby');
 state=step(state,'cinematic-complete');
 assert.equal(state.stage,'ready');
 assert.equal(state.hasShownLobby,true);
});

test('loading stays until auth, reconnect locks actions and does not repeat cinematic',()=>{
 let state=step(step(step(initialStartup(),'video-ready'),'reveal-complete'),'loading-enter-complete');
 assert.equal(state.stage,'loading');
 state=transitionStartup(state,{type:'connection',status:'ready'});
 assert.equal(state.stage,'loading','ready connection must not skip the authorization minimum');
 state=step(state,'authorization-minimum-elapsed');
 assert.equal(state.stage,'leaving-loading');
 state=step(step(state,'loading-exit-complete'),'cinematic-complete');
 assert.equal(state.stage,'ready');
 state=transitionStartup(state,{type:'connection',status:'reconnecting'});
 assert.equal(state.stage,'reconnecting');
 state=step(state,'loading-enter-complete');
 assert.equal(state.stage,'reconnecting');
 state=transitionStartup(state,{type:'connection',status:'ready'});
 assert.equal(state.stage,'leaving-loading');
 state=step(state,'loading-exit-complete');
 assert.equal(state.stage,'ready');
 assert.equal(state.hasShownLobby,true);
});

test('error stops startup and stale animation callbacks cannot unlock a session',()=>{
 let state=step(initialStartup(),'video-ready');
 state=transitionStartup(state,{type:'connection',status:'error'});
 assert.equal(state.stage,'revealing');
 state=step(state,'reveal-complete');
 assert.equal(state.stage,'error');
 state=step(step(state,'loading-exit-complete'),'cinematic-complete');
 assert.equal(state.stage,'error');
 state=transitionStartup(state,{type:'connection',status:'waiting'});
 assert.equal(state.stage,'loading');
});

test('a disconnect during zoom keeps lobby hidden until authorization and zoom finish',()=>{
 let state=step(step(initialStartup(),'video-ready'),'reveal-complete');
 state=step(state,'loading-enter-complete');
 state=transitionStartup(state,{type:'connection',status:'ready'});
 state=step(state,'authorization-minimum-elapsed');
 state=step(state,'loading-exit-complete');
 assert.equal(state.stage,'cinematic');
 assert.equal(state.cinematicStarted,true);
 state=transitionStartup(state,{type:'connection',status:'reconnecting'});
 assert.equal(state.stage,'loading');
 assert.equal(state.hasShownLobby,false,'a pending zoom does not mark startup complete');
 assert.equal(state.cinematicStarted,false);
 state=step(state,'loading-enter-complete');
 state=transitionStartup(state,{type:'connection',status:'ready'});
 state=step(state,'loading-exit-complete');
 assert.equal(state.stage,'cinematic');
 assert.equal(state.cinematicStarted,true);
 assert.equal(state.hasShownLobby,false);
 state=step(state,'cinematic-complete');
 assert.equal(state.stage,'ready');
});
