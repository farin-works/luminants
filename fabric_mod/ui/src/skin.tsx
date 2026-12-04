import {useEffect, useRef, useState} from 'react';
import {IdleAnimation, SkinViewer} from 'skinview3d';
import type {Palette} from './bridge';

interface Props {
 url?:string;
 skinModel?:string;
 rotation:number;
 onRotate:(delta:number)=>void;
 onReset:()=>void;
 onPalette:(palette?:Palette)=>void;
 animated?:boolean;
 frameRate?:number;
 windowActive?:boolean;
}

/** One WebGL viewer for the active tab. The viewer owns its canvas and controls. */
export function SkinPreview({url,skinModel,rotation,onRotate,onReset,onPalette,animated=true,frameRate=60,windowActive=true}:Props){
 const container=useRef<HTMLDivElement>(null);
 const viewer=useRef<SkinViewer|null>(null);
 const active=useRef(windowActive);
 const idle=useRef<IdleAnimation|null>(null);
 if(idle.current===null)idle.current=new IdleAnimation();
 const skinReady=useRef(false);
 const loadedSkin=useRef('');
 const loadVersion=useRef(0);
 const [unavailable,setUnavailable]=useState(false);

 active.current=windowActive;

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
  instance.autoRotate=false;
  // Only the library's built-in ambient/camera lights are used.
  instance.globalLight.intensity=2.4;
  instance.cameraLight.intensity=.7;
  instance.controls.enablePan=false;
  instance.controls.enableZoom=false;
  instance.playerObject.rotation.y=-Math.PI/7;
  const resize=()=>{if(!host.isConnected)return;instance.setSize(Math.max(1,host.clientWidth),Math.max(1,host.clientHeight));if(active.current)instance.render();};
  const observer=new ResizeObserver(resize);
  observer.observe(host);
  const renderOnce=()=>{if(active.current)instance.render();};
  instance.controls.addEventListener('change',renderOnce);
  const lost=(event:Event)=>{event.preventDefault();skinReady.current=false;setUnavailable(true);};
  canvas.addEventListener('webglcontextlost',lost);
  resize();
  return()=>{
   loadVersion.current++;
   loadedSkin.current='';
   skinReady.current=false;
   observer.disconnect();
   instance.controls.removeEventListener('change',renderOnce);
   canvas.removeEventListener('webglcontextlost',lost);
   instance.dispose();
   viewer.current=null;
   canvas.remove();
  };
 },[Boolean(url)]);

 // Zero RAF callbacks while minimized, on hidden tabs, or with animation off.
 useEffect(()=>{
  const instance=viewer.current;
  if(!instance||!animated||!windowActive||!url)return;
  let raf=0,last=0;
  const frame=(now:number)=>{
   raf=window.requestAnimationFrame(frame);
   if(!skinReady.current)return;
   const interval=1000/Math.max(1,Math.min(120,frameRate));
   if(now-last<interval)return;
   const delta=last===0?0:Math.min(.1,(now-last)/1000);
   last=now;
   idle.current?.update(instance.playerObject,delta);
   instance.render();
  };
  raf=window.requestAnimationFrame(frame);
  return()=>window.cancelAnimationFrame(raf);
 },[animated,windowActive,frameRate,Boolean(url)]);

 useEffect(()=>{
  const instance=viewer.current;
  if(!instance)return;
  if(!url){instance.loadSkin(null);skinReady.current=false;setUnavailable(true);onPalette(undefined);return;}
  const key=url+'|'+(skinModel||'auto-detect');
  if(loadedSkin.current===key)return;
  loadedSkin.current=key;
  const version=++loadVersion.current;
  const model=skinModel==='slim'?'slim':skinModel==='wide'||skinModel==='classic'?'default':'auto-detect';
  void instance.loadSkin(url!,{model}).then(()=>{
   if(version===loadVersion.current&&!instance.disposed){skinReady.current=true;setUnavailable(false);instance.render();}
  }).catch(error=>{
   if(version===loadVersion.current){skinReady.current=false;setUnavailable(true);console.warn('[Luminants] Skin texture unavailable',error);}
  });
  onPalette(undefined);
 },[url,skinModel,onPalette]);

 useEffect(()=>{
  const instance=viewer.current;
  if(!instance)return;
  instance.playerObject.rotation.y=(-25+rotation)*Math.PI/180;
  if(active.current)instance.render();
 },[rotation]);

 useEffect(()=>{
  const instance=viewer.current;
  if(!instance)return;
  if(!animated){instance.animation=null;instance.render();}
 },[animated]);

 return <div ref={container} className='skin-model' tabIndex={0}
  aria-label='3D-модель игрока. Перетащите мышью для вращения, дважды нажмите для сброса.'
  onDoubleClick={()=>{viewer.current?.resetCameraPose();onReset();}}
  onKeyDown={event=>{
   if(event.key==='ArrowLeft'||event.key==='ArrowRight'){event.preventDefault();onRotate(event.key==='ArrowLeft'?-15:15);}
   if(event.key==='Enter'){viewer.current?.resetCameraPose();onReset();}
  }}>
  {unavailable?<div className='skin-static' role='img' aria-label='Статичный скин игрока'>
   {url?<><span style={{backgroundImage:`url(${url})`}}/><span className='skin-static-hat' style={{backgroundImage:`url(${url})`}}/></>:null}
   <small>{url?'3D недоступно':'Скин недоступен'}</small>
  </div>:null}
 </div>;
}
