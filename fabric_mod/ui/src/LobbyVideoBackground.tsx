import {memo,useEffect,useRef,useState} from 'react';
import './video-background.css';

interface Props {
 revealed:boolean; cinematic:boolean; reducedMotion?:boolean;
 onReady:()=>void; onRevealComplete:()=>void; onCinematicComplete:()=>void;
 onError?:(reason:string)=>void;
}
const mp4='/media/lobby_bg.mp4',webm='/media/lobby_bg.webm',poster='/media/lobby_bg_poster.jpg';

function preferredSource(){
 const probe=document.createElement('video');
 // MCEF/CEF on Linux can omit proprietary H.264 codecs. Prefer bundled VP9.
 return probe.canPlayType('video/webm; codecs="vp9"')?webm:mp4;
}

export const LobbyVideoBackground=memo(function LobbyVideoBackground({revealed,cinematic,reducedMotion=false,onReady,onRevealComplete,onCinematicComplete,onError}:Props){
 const video=useRef<HTMLVideoElement>(null),layer=useRef<HTMLDivElement>(null),scene=useRef<HTMLDivElement>(null);
 const callbacks=useRef({onReady,onRevealComplete,onCinematicComplete,onError});
 callbacks.current={onReady,onRevealComplete,onCinematicComplete,onError};
 const [source,setSource]=useState(preferredSource);
 const [fallback,setFallback]=useState(false);
 useEffect(()=>{
  const el=video.current;if(!el)return;
  let disposed=false,ready=false,recovering=false,lastTime=el.currentTime,lastProgress=performance.now();
  const signal=()=>{if(!disposed&&!ready){ready=true;clearTimeout(timeout);callbacks.current.onReady();}};
  const fail=(reason:string)=>{
   if(disposed||recovering)return;
   el.pause();console.warn('[Luminants] Lobby video:',source,reason);callbacks.current.onError?.(reason);
   if(source===webm){recovering=true;setSource(mp4);return;}
   setFallback(true);signal();
   recovering=true;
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
  void el.play().catch(()=>fail('playback unavailable'));
  return()=>{disposed=true;clearTimeout(timeout);clearInterval(watchdog);el.removeEventListener('loadeddata',decoded);el.removeEventListener('playing',decoded);el.removeEventListener('timeupdate',progress);el.removeEventListener('error',error);el.pause();};
 },[source]);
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
   <video ref={video} src={source} poster={poster} autoPlay muted loop playsInline preload="auto" className="luminants-lobby-video" style={fallback?{visibility:'hidden'}:undefined}/>
  </div>
 </div>;
});
