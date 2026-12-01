import {useEffect,useRef} from 'react';
import type {RawState} from './bridge';
import {hasVerifiedLobby} from './startup';
const clamp=(n:number|undefined)=>Number.isFinite(n)?Math.max(0,Math.min(1,n!)):0;
let audio:HTMLAudioElement|undefined;
let target=0,eligible=false,frame=0,attempting=false,epoch=0;
function fade(){
 cancelAnimationFrame(frame);
 if(!audio)return;
 const a=audio,from=a.volume,to=target,start=performance.now();
 const tick=(now:number)=>{const p=Math.min(1,(now-start)/450);a.volume=from+(to-from)*p;if(p<1)frame=requestAnimationFrame(tick);else if(!eligible||target===0)a.pause();};
 frame=requestAnimationFrame(tick);
}
function start(){
 if(!eligible||target===0||attempting)return;
 if(!audio){audio=new Audio('/media/lobby_bg.m4a');audio.loop=true;audio.preload='none';audio.volume=0;}
 if(!audio.paused)return;
 attempting=true;const generation=epoch;
 void audio.play().then(()=>{attempting=false;if(generation!==epoch&&(!eligible||target===0)){audio?.pause();return;}fade();}).catch(()=>{attempting=false;});
}
function update(allowed:boolean,volume:number){
 if(allowed===eligible&&volume===target)return;
 eligible=allowed;target=allowed?volume:0;epoch++;
 if(eligible&&target>0){if(audio&&!audio.paused)fade();else start();}else fade();
}
function stop(){eligible=false;target=0;epoch++;cancelAnimationFrame(frame);if(audio){audio.pause();audio.volume=0;}}
export function useLobbyMusic(state:RawState,failed:boolean,preview:boolean){
 const wasVerified=useRef(false);
 const verified=hasVerifiedLobby(state);
 if(verified)wasVerified.current=true;
 if(failed||state.phase==='error')wasVerified.current=false;
 // A transient WebSocket reconnect must not restart the already playing lobby track.
 const connectedOrRecovering=verified||(state.phase==='reconnecting'&&wasVerified.current);
 const allowed=!preview&&!failed&&connectedOrRecovering&&state.settings?.musicEnabled===true;
 const volume=clamp(state.settings?.musicVolume)*clamp(state.gameMusicVolume);
 useEffect(()=>{update(allowed,volume);},[allowed,volume]);
 useEffect(()=>{const gesture=()=>start();window.addEventListener('pointerdown',gesture);window.addEventListener('keydown',gesture);window.addEventListener('pagehide',stop);return()=>{window.removeEventListener('pointerdown',gesture);window.removeEventListener('keydown',gesture);window.removeEventListener('pagehide',stop);stop();};},[]);
}
