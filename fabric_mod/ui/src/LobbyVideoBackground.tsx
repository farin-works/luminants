import {memo,useEffect,useRef,useState} from 'react';
import './video-background.css';
import {VideoHealth} from './video-health';

interface Props {
 revealed:boolean; cinematic:boolean; reducedMotion?:boolean;enabled?:boolean;paused?:boolean;
 onReady:()=>void; onRevealComplete:()=>void; onCinematicComplete:()=>void;
 onError?:(reason:string)=>void;
}
const webm='/media/lobby_bg.webm',poster='/media/lobby_bg_poster.jpg';

export const LobbyVideoBackground=memo(function LobbyVideoBackground({revealed,cinematic,reducedMotion=false,enabled=true,paused=false,onReady,onRevealComplete,onCinematicComplete,onError}:Props){
 const video=useRef<HTMLVideoElement>(null),layer=useRef<HTMLDivElement>(null),scene=useRef<HTMLDivElement>(null);
 const callbacks=useRef({onReady,onRevealComplete,onCinematicComplete,onError});
 callbacks.current={onReady,onRevealComplete,onCinematicComplete,onError};
 const [fallback,setFallback]=useState(false);
 const pausedRef=useRef(paused);
 pausedRef.current=paused;
 const setPlayback=useRef<(playing:boolean)=>void>(()=>{});
 useEffect(()=>{if(enabled)setFallback(false);},[enabled]);
 useEffect(()=>{
  if(!enabled)callbacks.current.onReady();
 },[enabled]);
 useEffect(()=>{
  const el=video.current;if(!el||!enabled)return;
  const health=new VideoHealth();
  let disposed=false,ready=false,recovering=false,lastTime=el.currentTime;
  let watchdog=0,operation=0,wantsPlayback=false;
  const stopWatchdog=()=>{if(watchdog){window.clearInterval(watchdog);watchdog=0;}};
  const signal=()=>{if(!disposed&&!ready){ready=true;callbacks.current.onReady();}};
  const fail=(reason:string)=>{
   if(disposed||recovering)return;
   recovering=true;operation++;stopWatchdog();health.fail();
   el.pause();console.warn('[Luminants] Lobby video:',reason);callbacks.current.onError?.(reason);
   setFallback(true);signal();
  };
  const decoded=()=>{if(disposed||recovering||el.readyState<2||!el.videoWidth)return;health.decoded(performance.now());signal();};
  const progress=()=>{
   if(disposed||recovering)return;
   if(Math.abs(el.currentTime-lastTime)>.05){lastTime=el.currentTime;health.progress(performance.now());}
  };
  const error=()=>fail(`media error ${el.error?.code??'unknown'}`);
  setPlayback.current=(playing:boolean)=>{
   if(disposed||recovering||playing===wantsPlayback)return;
   wantsPlayback=playing;
   const version=++operation;
   if(!playing){health.pause();stopWatchdog();el.pause();return;}
   health.resume(performance.now());
   watchdog=window.setInterval(()=>{
    const problem=health.check(performance.now());
    if(problem)fail(problem);
   },1000);
   void el.play().catch(()=>{
    if(!disposed&&version===operation&&wantsPlayback)fail('playback unavailable');
   });
  };
  el.addEventListener('loadeddata',decoded);el.addEventListener('playing',decoded);
  el.addEventListener('timeupdate',progress);el.addEventListener('error',error);
  if(el.readyState>=2)decoded();
  // Chromium running as an offscreen MCEF browser may report document.hidden
  // even while its texture is visible in Minecraft. Never gate playback on it.
  setPlayback.current(!pausedRef.current);
  return()=>{
   disposed=true;operation++;health.dispose();stopWatchdog();setPlayback.current=()=>{};
   el.removeEventListener('loadeddata',decoded);
   el.removeEventListener('playing',decoded);
   el.removeEventListener('timeupdate',progress);
   el.removeEventListener('error',error);
   el.pause();el.removeAttribute('src');el.load();
  };
 },[enabled]);
 useEffect(()=>{
  if(enabled&&!fallback)setPlayback.current(!paused);
 },[paused,enabled,fallback]);
 useEffect(()=>{
  if(!revealed)return;const el=layer.current;if(!el)return;
  let done=false;const finish=()=>{if(!done){done=true;callbacks.current.onRevealComplete();}};
  const end=(event:AnimationEvent)=>{if(event.target===el&&event.animationName==='luminants-video-in')finish();};
  el.addEventListener('animationend',end);const timer=window.setTimeout(finish,reducedMotion||matchMedia('(prefers-reduced-motion: reduce)').matches?0:1100);
  return()=>{done=true;clearTimeout(timer);el.removeEventListener('animationend',end);};
 },[revealed,reducedMotion]);
 useEffect(()=>{
  if(!cinematic)return;const el=scene.current;if(!el)return;
  let done=false;const finish=()=>{if(!done){done=true;callbacks.current.onCinematicComplete();}};
  const end=(event:AnimationEvent)=>{if(event.target===el&&event.animationName==='luminants-video-zoom')finish();};
  el.addEventListener('animationend',end);const timer=window.setTimeout(finish,reducedMotion||matchMedia('(prefers-reduced-motion: reduce)').matches?0:1050);
  return()=>{done=true;clearTimeout(timer);el.removeEventListener('animationend',end);};
 },[cinematic,reducedMotion]);
 return <div className="luminants-video-layer" ref={layer} data-revealed={revealed} data-reduced={reducedMotion} aria-hidden="true">
  <div className="luminants-video-scene" ref={scene} data-cinematic={cinematic}>
   {enabled&&!fallback?<video ref={video} src={webm} poster={poster} autoPlay={!paused} muted loop playsInline preload="auto" className="luminants-lobby-video"/>:<img className="luminants-lobby-poster" src={poster} alt=""/>}
  </div>
 </div>;
});
