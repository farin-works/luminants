import {memo,useEffect,useRef,useState} from 'react';
import './video-background.css';

interface Props {
 revealed:boolean; cinematic:boolean; reducedMotion?:boolean;
 onReady:()=>void; onRevealComplete:()=>void; onCinematicComplete:()=>void;
 onError?:(reason:string)=>void;
}
const source='/media/lobby_bg.mp4',poster='/media/lobby_bg_poster.jpg';

export const LobbyVideoBackground=memo(function LobbyVideoBackground({revealed,cinematic,reducedMotion=false,onReady,onRevealComplete,onCinematicComplete,onError}:Props){
 const video=useRef<HTMLVideoElement>(null),layer=useRef<HTMLDivElement>(null),scene=useRef<HTMLDivElement>(null);
 const callbacks=useRef({onReady,onRevealComplete,onCinematicComplete,onError});
 callbacks.current={onReady,onRevealComplete,onCinematicComplete,onError};
 const [fallback,setFallback]=useState(false);
 useEffect(()=>{
  const el=video.current;if(!el)return;
  let disposed=false,ready=false,frame:number|undefined;
  const signal=()=>{if(!disposed&&!ready){ready=true;clearTimeout(timeout);callbacks.current.onReady();}};
  const fail=(reason:string)=>{if(disposed)return;el.pause();setFallback(true);console.warn('[Luminants] Lobby video:',reason);callbacks.current.onError?.(reason);signal();};
  const decoded=()=>{if(ready||disposed)return;if(typeof el.requestVideoFrameCallback==='function'){if(frame===undefined)frame=el.requestVideoFrameCallback(signal);}else signal();};
  const error=()=>fail(`media error ${el.error?.code??'unknown'}`);
  const timeout=window.setTimeout(()=>fail('first decoded frame timed out'),12000);
  const visibility=()=>{if(document.hidden)el.pause();else if(!el.error)void el.play().catch(()=>fail('playback unavailable'));};
  el.addEventListener('loadeddata',decoded);el.addEventListener('error',error);document.addEventListener('visibilitychange',visibility);
  if(el.readyState>=2)decoded();visibility();
  return()=>{disposed=true;clearTimeout(timeout);if(frame!==undefined)el.cancelVideoFrameCallback(frame);el.removeEventListener('loadeddata',decoded);el.removeEventListener('error',error);document.removeEventListener('visibilitychange',visibility);el.pause();};
 },[]);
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
