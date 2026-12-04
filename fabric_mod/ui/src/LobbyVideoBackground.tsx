import {memo,useEffect,useRef,useState} from 'react';
import './video-background.css';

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
 useEffect(()=>{if(enabled)setFallback(false);},[enabled]);
 useEffect(()=>{
  if(!enabled)callbacks.current.onReady();
 },[enabled]);
 useEffect(()=>{
  const el=video.current;if(!el||!enabled)return;
  let disposed=false,ready=false,recovering=false,lastTime=el.currentTime,lastProgress=performance.now();
  const signal=()=>{if(!disposed&&!ready){ready=true;clearTimeout(timeout);callbacks.current.onReady();}};
  const fail=(reason:string)=>{
   if(disposed||recovering)return;
   recovering=true;el.pause();console.warn('[Luminants] Lobby video:',reason);callbacks.current.onError?.(reason);
   setFallback(true);signal();
  };
  const decoded=()=>{if(disposed||recovering||el.readyState<2||!el.videoWidth)return;lastProgress=performance.now();signal();};
  const progress=()=>{if(disposed||recovering)return;if(Math.abs(el.currentTime-lastTime)>.05){lastTime=el.currentTime;lastProgress=performance.now();}};
  const error=()=>fail(`media error ${el.error?.code??'unknown'}`);
  const timeout=window.setTimeout(()=>fail('first decoded frame timed out'),12000);
  const watchdog=window.setInterval(()=>{if(ready&&!recovering&&performance.now()-lastProgress>6500)fail('playback stopped advancing');},1500);
  el.addEventListener('loadeddata',decoded);el.addEventListener('playing',decoded);
  el.addEventListener('timeupdate',progress);el.addEventListener('error',error);
  if(el.readyState>=2)decoded();
  // Chromium running as an offscreen MCEF browser may report document.hidden
  // even while its texture is visible in Minecraft. Never gate playback on it.
  if(!paused)void el.play().catch(()=>fail('playback unavailable'));
  return()=>{disposed=true;clearTimeout(timeout);clearInterval(watchdog);el.removeEventListener('loadeddata',decoded);el.removeEventListener('playing',decoded);el.removeEventListener('timeupdate',progress);el.removeEventListener('error',error);el.pause();el.removeAttribute('src');el.load();};
 },[enabled]);
 useEffect(()=>{
  const el=video.current;if(!el||!enabled||fallback)return;
  if(paused)el.pause();
  else void el.play().catch(()=>setFallback(true));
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
   {enabled&&!fallback?<video ref={video} src={webm} poster={poster} autoPlay muted loop playsInline preload="auto" className="luminants-lobby-video"/>:<img className="luminants-lobby-poster" src={poster} alt=""/>}
  </div>
 </div>;
});
