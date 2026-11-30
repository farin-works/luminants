import {useEffect,useState,useRef,type CSSProperties} from 'react';
import type {Palette} from './bridge';
type Part={name:string;w:number;h:number;d:number;x:number;y:number;z?:number;uv:[number,number];legacy?:[number,number]};
const parts:Part[]=[{name:'head',w:8,h:8,d:8,x:8,y:0,uv:[0,0]},{name:'body',w:8,h:12,d:4,x:8,y:8,uv:[16,16]},{name:'right-arm',w:4,h:12,d:4,x:4,y:8,uv:[40,16]},{name:'left-arm',w:4,h:12,d:4,x:16,y:8,uv:[32,48],legacy:[40,16]},{name:'right-leg',w:4,h:12,d:4,x:8,y:20,uv:[0,16]},{name:'left-leg',w:4,h:12,d:4,x:12,y:20,uv:[16,48],legacy:[0,16]}];
type Face={name:string;image:string;w:number;h:number};
type Model={parts:{part:Part;faces:Face[]}[];palette:Palette};
function build(img:HTMLImageElement,skinModel?:string):Model|undefined{
 if(img.width!==64||(img.height!==32&&img.height!==64))return;
 const canvas=document.createElement('canvas');canvas.width=64;canvas.height=img.height;const ctx=canvas.getContext('2d');if(!ctx)return;
 ctx.drawImage(img,0,0);
 // Modern slim skins leave the unused fourth-column UV strips transparent.
 // Explicit host model metadata takes priority; legacy skins are always classic.
 const transparent=(x:number,y:number,w:number,h:number)=>{const data=ctx.getImageData(x,y,w,h).data;for(let i=3;i<data.length;i+=4)if(data[i]!==0)return false;return true;};
 const slim=img.height===64&&(skinModel==='slim'||(skinModel!=='wide'&&skinModel!=='classic'&&skinModel!=='default'&&transparent(54,20,2,12)&&transparent(46,52,2,12)));
 const geometry=slim?parts.map(p=>p.name.endsWith('-arm')?{...p,w:3,x:p.name==='right-arm'?5:16}:p):parts;
 const pixels=ctx.getImageData(0,16,64,16).data;
 const bins=new Map<string,{r:number;g:number;b:number;n:number}>();
 for(let i=0;i<pixels.length;i+=4){const [r,g,b,a]=pixels.slice(i,i+4);if(a<180)continue;const k=[r>>5,g>>5,b>>5].join(',');const v=bins.get(k)??{r:0,g:0,b:0,n:0};v.r+=r;v.g+=g;v.b+=b;v.n++;bins.set(k,v);}
 const colors=[...bins.values()].sort((a,b)=>b.n-a.n).map(v=>({rgb:[v.r/v.n,v.g/v.n,v.b/v.n],n:v.n}));const rgb=(v:number[])=>'#'+v.map(x=>Math.round(Math.max(0,Math.min(255,x))).toString(16).padStart(2,'0')).join('');
 const dom=colors[0]?.rgb??[80,82,90],other=colors.find(c=>c.rgb.some((v,i)=>Math.abs(v-dom[i])>55))?.rgb??dom;
 const accent=colors.find(c=>c.n>=8&&Math.max(...c.rgb)-Math.min(...c.rgb)>65)?.rgb??[185,188,194];
 const lum=dom.reduce((a,b)=>a+b,0)/3;const factor=lum>105?105/lum:lum<45?45/Math.max(1,lum):1;
 const palette={base:rgb(dom.map(v=>v*factor)),secondary:rgb(other.map(v=>v*.42)),accent:rgb(accent.map(v=>Math.max(45,v)))};
 const crop=(x:number,y:number,w:number,h:number)=>{const c=document.createElement('canvas');c.width=w;c.height=h;c.getContext('2d')!.drawImage(img,x,y,w,h,0,0,w,h);return c.toDataURL();};
 return {palette,parts:geometry.map(part=>{const {w,h,d}=part;const [u,v]=img.height===32&&part.legacy?part.legacy:part.uv;const regions:[string,number,number,number,number][]=[['front',u+d,v+d,w,h],['right',u,v+d,d,h],['back',u+d+w+d,v+d,w,h],['left',u+d+w,v+d,d,h],['top',u+d,v,w,d],['bottom',u+d+w,v,w,d]];return {part,faces:regions.map(([name,x,y,w,h])=>({name,w,h,image:crop(x,y,w,h)}))};})};
}
export function SkinPreview({url,skinModel,rotation,onRotate,onReset,onPalette}:{url?:string;skinModel?:string;rotation:number;onRotate:(delta:number)=>void;onReset:()=>void;onPalette:(p?:Palette)=>void}){
 const [model,setModel]=useState<Model>();const [dragAngle,setDragAngle]=useState<number>();const start=useRef<number|null>(null);
 useEffect(()=>{let alive=true;setModel(undefined);onPalette(undefined);if(url!=='/api/skin')return;const img=new Image();img.onload=()=>{if(!alive)return;try{const m=build(img,skinModel);setModel(m);onPalette(m?.palette);}catch{setModel(undefined);}};img.onerror=()=>{if(alive)setModel(undefined);};img.src=url;return()=>{alive=false;};},[url,skinModel,onPalette]);
 if(!model)return <div className="skin-unavailable">Скин недоступен</div>;
 return <div className="skin-model" tabIndex={0} aria-label="Модель скина. Стрелки для поворота, Enter для сброса." onKeyDown={e=>{if(e.key==='ArrowLeft'||e.key==='ArrowRight'){e.preventDefault();onRotate(e.key==='ArrowLeft'?-15:15);}if(e.key==='Enter')onReset();}} onDoubleClick={onReset} onPointerDown={e=>{start.current=e.clientX;e.currentTarget.setPointerCapture(e.pointerId);}} onPointerMove={e=>{if(start.current!==null)setDragAngle(Math.max(-180,Math.min(180,e.clientX-start.current)));}} onPointerUp={e=>{if(start.current!==null)onRotate(Math.max(-180,Math.min(180,e.clientX-start.current)));start.current=null;setDragAngle(undefined);}} onPointerCancel={()=>{start.current=null;setDragAngle(undefined);}}>
 <div className="skin-world" style={{transform:'rotateX(-9deg) rotateY('+(-25+rotation+(dragAngle??0))+'deg)'}}>{model.parts.map(({part,faces})=><div key={part.name} className="skin-part" style={{'--w':part.w,'--h':part.h,'--d':part.d,'--x':part.x,'--y':part.y} as CSSProperties}>{faces.map(f=><div key={f.name} className={'skin-plane '+f.name} style={{backgroundImage:'url('+f.image+')','--fw':f.w,'--fh':f.h} as CSSProperties}/>)}</div>)}</div>
 </div>
}
