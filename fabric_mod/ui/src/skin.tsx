import {useEffect, useRef, useState} from 'react';
import {IdleAnimation, SkinViewer} from 'skinview3d';
import {FrameScheduler} from './frame-scheduler';

interface Props {
 url?:string;
 skinModel?:string;
 rotation:number;
 onRotate:(delta:number)=>void;
 onReset:()=>void;
 skinRevision?:number|string;
 animated?:boolean;
 frameRate?:number;
 windowActive?:boolean;
}

/** One WebGL viewer for the active tab. The viewer owns its canvas and controls. */
export function SkinPreview({url,skinModel,rotation,onRotate,onReset,skinRevision,animated=true,frameRate=60,windowActive=true}:Props){
 const container=useRef<HTMLDivElement>(null);
 const viewer=useRef<SkinViewer|null>(null);
 const active=useRef(windowActive);
 const idle=useRef<IdleAnimation|null>(null);
 if(idle.current===null)idle.current=new IdleAnimation();
 const skinReady=useRef(false);
 const loadedSkin=useRef('');
 const loadVersion=useRef(0);
 const [unavailable,setUnavailable]=useState(false);
 const settings=useRef({animated,frameRate,windowActive});
 const invalidate=useRef<()=>void>(()=>{});
 const resetSchedule=useRef<()=>void>(()=>{});

 active.current=windowActive;
 settings.current={animated,frameRate,windowActive};

 useEffect(()=>{
  const host=container.current;
  if(!host||!url)return;
  const canvas=document.createElement('canvas');
  canvas.className='skin-canvas';
  host.appendChild(canvas);
  let instance:SkinViewer;
  try {
   instance=new SkinViewer({canvas,width:Math.max(1,host.clientWidth),height:Math.max(1,host.clientHeight),pixelRatio:Math.min(window.devicePixelRatio||1,1.5),zoom:.84,enableControls:true,renderPaused:true});
  } catch(error){
   console.warn('[Luminants] SkinView3D/WebGL unavailable',error);
   setUnavailable(true);
   canvas.remove();
   return;
  }
  viewer.current=instance;
  const clock=new FrameScheduler();
  let disposed=false,contextLost=false,raf=0,dirty=true;
  const cancel=()=>{if(raf){window.cancelAnimationFrame(raf);raf=0;}};
  const request=()=>{if(!disposed&&!contextLost&&active.current&&!raf)raf=window.requestAnimationFrame(draw);};
  const draw=(now:number)=>{
   raf=0;
   if(disposed||contextLost||!active.current)return;
   const animating=settings.current.animated&&skinReady.current;
   if(animating){
    const next=clock.step(now,settings.current.frameRate);
    if(next.render){idle.current?.update(instance.playerObject,next.delta);dirty=true;}
   }
   if(dirty){instance.render();dirty=false;}
   if(animating)request();
  };
  invalidate.current=()=>{dirty=true;request();};
  resetSchedule.current=()=>{cancel();clock.reset();dirty=true;request();};
  instance.autoRotate=false;
  // Only the library's built-in ambient/camera lights are used.
  instance.globalLight.intensity=2.4;
  instance.cameraLight.intensity=.7;
  instance.controls.enablePan=false;
  instance.controls.enableZoom=false;
  instance.playerObject.rotation.y=-Math.PI/7;
  let width=0,height=0;
  const resize=()=>{
   if(!host.isConnected)return;
   const nextWidth=Math.max(1,host.clientWidth),nextHeight=Math.max(1,host.clientHeight);
   if(width===nextWidth&&height===nextHeight)return;
   width=nextWidth;height=nextHeight;
   instance.setSize(width,height);
   invalidate.current();
  };
  const observer=new ResizeObserver(resize);
  observer.observe(host);
  const renderOnce=()=>invalidate.current();
  instance.controls.addEventListener('change',renderOnce);
  const lost=(event:Event)=>{event.preventDefault();contextLost=true;cancel();setUnavailable(true);};
  const restored=()=>{if(disposed)return;contextLost=false;clock.reset();setUnavailable(false);invalidate.current();};
  canvas.addEventListener('webglcontextlost',lost);
  canvas.addEventListener('webglcontextrestored',restored);
  resize();
  return()=>{
   disposed=true;cancel();invalidate.current=()=>{};resetSchedule.current=()=>{};
   loadVersion.current++;
   loadedSkin.current='';
   skinReady.current=false;
   observer.disconnect();
   instance.controls.removeEventListener('change',renderOnce);
   canvas.removeEventListener('webglcontextlost',lost);
   canvas.removeEventListener('webglcontextrestored',restored);
   instance.dispose();
   viewer.current=null;
   canvas.remove();
  };
 },[Boolean(url)]);

 // One RAF owner. When animation is disabled, controls/resize/skin changes
 // schedule a single coalesced render without a background WebGL render loop.
 useEffect(()=>{
  resetSchedule.current();
 },[animated,windowActive,frameRate,Boolean(url)]);

 useEffect(()=>{
  const instance=viewer.current;
  if(!instance)return;
  if(!url){instance.loadSkin(null);skinReady.current=false;setUnavailable(true);invalidate.current();return;}
  const key=url+'|'+(skinModel||'auto-detect')+'|'+String(skinRevision??'');
  if(loadedSkin.current===key)return;
  loadedSkin.current=key;
  skinReady.current=false;
  const version=++loadVersion.current;
  const model=skinModel==='slim'?'slim':skinModel==='wide'||skinModel==='classic'?'default':'auto-detect';
  // Loading the URL directly in SkinViewer starts an asynchronous operation
  // that may mutate the viewer after the account has already changed. Decode
  // independently and hand over only the current image to the active viewer.
  const image=new Image();
  image.crossOrigin='anonymous';
  const apply=()=>{
   if(version!==loadVersion.current||instance.disposed)return;
   try{
    // HTMLImageElement is a synchronous SkinView3D source.
    instance.loadSkin(image,{model});
    skinReady.current=true;
    setUnavailable(false);
    resetSchedule.current();
   }catch(error){
    skinReady.current=false;setUnavailable(true);
    console.warn('[Luminants] Skin texture unavailable',error);
   }
  };
  image.onload=apply;
  image.onerror=()=>{
   if(version===loadVersion.current){
    skinReady.current=false;setUnavailable(true);
    console.warn('[Luminants] Skin texture unavailable');
   }
  };
  const source=skinRevision===undefined?url:url+(url.includes('?')?'&':'?')+'lmSkinRevision='+encodeURIComponent(String(skinRevision));
  image.src=source;
  return()=>{image.onload=null;image.onerror=null;loadVersion.current++;};
 },[url,skinModel,skinRevision]);

 useEffect(()=>{
  const instance=viewer.current;
  if(!instance)return;
  instance.playerObject.rotation.y=(-25+rotation)*Math.PI/180;
  invalidate.current();
 },[rotation]);

 useEffect(()=>{
  const instance=viewer.current;
  if(!instance)return;
  if(!animated){instance.animation=null;invalidate.current();}
 },[animated]);

 return <div ref={container} className='skin-model' tabIndex={0}
  aria-label='3D-модель игрока. Перетащите мышью для вращения, дважды нажмите для сброса.'
  onDoubleClick={()=>{viewer.current?.resetCameraPose();onReset();invalidate.current();}}
  onKeyDown={event=>{
   if(event.key==='ArrowLeft'||event.key==='ArrowRight'){event.preventDefault();onRotate(event.key==='ArrowLeft'?-15:15);}
   if(event.key==='Enter'){viewer.current?.resetCameraPose();onReset();invalidate.current();}
  }}>
  {unavailable?<div className='skin-static' role='img' aria-label='Статичный скин игрока'>
   {url?<><span style={{backgroundImage:`url(${url})`}}/><span className='skin-static-hat' style={{backgroundImage:`url(${url})`}}/></>:null}
   <small>{url?'3D недоступно':'Скин недоступен'}</small>
  </div>:null}
 </div>;
}
