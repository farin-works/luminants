import {useEffect,useMemo,useRef,useState,type MutableRefObject} from 'react';
import type {NativeOptionField,RawState,SettingValue} from '../../bridge';
import './settings.css';

type Category='general'|'controls'|'graphics'|'audio';
type Values=Record<string,SettingValue>;
interface Draft {native:Values;lobby:Values}
export interface SettingsController {hasChanges:()=>boolean;changesFullscreen:()=>boolean;apply:()=>Promise<boolean>;discard:()=>void}
interface Props {
 state:RawState;
 pending:boolean;
 preview:boolean;
 controller:MutableRefObject<SettingsController|null>;
 submit:(native:Values,lobby:Values)=>Promise<boolean>;
 onClose:()=>void;
}

const categories:{id:Category;label:string}[]=[
 {id:'general',label:'Общие'},
 {id:'controls',label:'Управление'},
 {id:'graphics',label:'Графика'},
 {id:'audio',label:'Звук'}
];
const lobbyDefaults:Values={
 reducedMotion:false,effectsQuality:'MEDIUM',lobbyFrameRate:60,
 videoEnabled:true,skinAnimationEnabled:true,musicEnabled:true,musicVolume:.55
};
const labels:Record<string,string>={
 FAST:'Быстрая',FANCY:'Красивая',FABULOUS:'Великолепная',CUSTOM:'Пользовательская',
 ALL:'Все',DECREASED:'Уменьшены',MINIMAL:'Минимум',OFF:'Выключены',
 LOW:'Низкое',MEDIUM:'Среднее',HIGH:'Высокое'
};
const lobbyFrameRates=[30,45,60,90,120];
const sourceDraft=(state:RawState):Draft=>({
 native:Object.fromEntries(Object.entries(state.nativeOptions?.fields??{}).map(([key,field])=>[key,field.value])),
 lobby:Object.fromEntries(Object.entries(lobbyDefaults).map(([key,value])=>[key,(state.settings as Record<string,SettingValue>|undefined)?.[key]??value]))
});
const changed=(base:Values,draft:Values):Values=>Object.fromEntries(
 Object.entries(draft).filter(([key,value])=>base[key]!==value)
);
const equals=(a:Draft,b:Draft)=>JSON.stringify(a.native)===JSON.stringify(b.native)&&JSON.stringify(a.lobby)===JSON.stringify(b.lobby);

function SettingsNavigation({category,onChange}:{category:Category;onChange:(tab:Category)=>void}){
 return <nav className='settings-navigation' aria-label='Категории настроек'>
  {categories.map(entry=><button key={entry.id} type='button' className={entry.id===category?'active':''} aria-current={entry.id===category?'page':undefined} onClick={()=>onChange(entry.id)}>{entry.label}</button>)}
 </nav>;
}

function SettingsGroup({title,description,children}:{title:string;description?:string;children:React.ReactNode}){
 return <section className='settings-group'><div className='settings-group-title'><h2>{title}</h2>{description?<p>{description}</p>:null}</div><div className='settings-rows'>{children}</div></section>;
}

function SettingRow({name,description,children}:{name:string;description?:string;children:React.ReactNode}){
 return <div className='setting-row'><div className='setting-name'><span>{name}</span>{description?<small>{description}</small>:null}</div><div className='setting-control'>{children}</div></div>;
}

function Toggle({value,onChange,disabled=false}:{value:boolean;onChange:(value:boolean)=>void;disabled?:boolean}){
 return <div className='setting-segments' role='group' aria-label='Включить или выключить'>
  <button type='button' className={value?'active':''} aria-pressed={value} disabled={disabled} onClick={()=>onChange(true)}>Вкл.</button>
  <button type='button' className={!value?'active':''} aria-pressed={!value} disabled={disabled} onClick={()=>onChange(false)}>Выкл.</button>
 </div>;
}

function Slider({value,min,max,step,onChange,disabled=false,format}:{value:number;min:number;max:number;step:number;onChange:(value:number)=>void;disabled?:boolean;format?:(value:number)=>string}){
 return <div className='setting-slider'><output>{format?format(value):value}</output><input aria-label='Значение' type='range' min={min} max={max} step={step} value={value} disabled={disabled} onChange={event=>onChange(Number(event.target.value))}/></div>;
}

function NativeRow({name,field,value,onChange}:{name:string;field:NativeOptionField;value:SettingValue;onChange:(value:SettingValue)=>void}){
 const disabled=!field.available;
 const valueNumber=typeof value==='number'?value:0;
 let control:React.ReactNode;
 if(field.kind==='boolean')control=<Toggle value={value===true} disabled={disabled} onChange={onChange}/>;
 else if(field.kind==='select')control=<select value={String(value)} disabled={disabled} aria-label={field.label} onChange={event=>onChange(event.target.value)}>
  {field.choices?.map(option=><option key={option} value={option} disabled={option==='CUSTOM'}>{labels[option]??option}</option>)}
 </select>;
 else {
  const minimum=field.min??0,maximum=field.max??100;
  control=<Slider value={valueNumber} min={minimum} max={maximum} step={field.step??1} disabled={disabled}
   format={v=>name==='gameFps'&&v>=maximum?'Без ограничений':name==='guiScale'&&v===0?'Авто':name.startsWith('volume')?Math.round(v*100)+'%':String(v)}
   onChange={onChange}/>;
 }
 return <SettingRow name={field.label} description={field.restartRequired?'Изменение потребует перезапуска':undefined}>{control}</SettingRow>;
}

export function SettingsScreen({state,pending,preview,controller,submit,onClose}:Props){
 const [category,setCategory]=useState<Category>('general');
 const baseline=useMemo(()=>sourceDraft(state),[state.nativeOptions,state.settings]);
 const [draft,setDraft]=useState<Draft>(baseline);
 const oldBaseline=useRef(baseline);
 const [message,setMessage]=useState('');
 const [fullscreenConfirmation,setFullscreenConfirmation]=useState<{before:boolean}|null>(null);
 const busy=useRef(false);
 const submitRef=useRef(submit);
 submitRef.current=submit;
 const unsaved=!equals(baseline,draft);

 // Vanilla settings can change outside Luminants while the user has a draft.
 // Update untouched values without erasing edits that are still being adjusted.
 useEffect(()=>{
  setDraft(prev=>({
   native:{...baseline.native,...changed(oldBaseline.current.native,prev.native)},
   lobby:{...baseline.lobby,...changed(oldBaseline.current.lobby,prev.lobby)}
  }));
  oldBaseline.current=baseline;
 },[baseline]);

 const editNative=(key:string,value:SettingValue)=>setDraft(prev=>({...prev,native:{...prev.native,[key]:value}}));
 const editLobby=(key:string,value:SettingValue)=>setDraft(prev=>({...prev,lobby:{...prev.lobby,[key]:value}}));
 const discard=()=>{
  setDraft(baseline);
  setMessage('');
  if(fullscreenConfirmation){void submitRef.current({fullscreen:fullscreenConfirmation.before},{});setFullscreenConfirmation(null);}
 };
 const apply=async():Promise<boolean>=>{
  if(preview||pending||busy.current||fullscreenConfirmation)return false;
  const native=changed(baseline.native,draft.native),lobby=changed(baseline.lobby,draft.lobby);
  if(Object.keys(native).length===0&&Object.keys(lobby).length===0)return true;
  busy.current=true;
  try {
   const ok=await submit(native,lobby);
   if(ok){
    setMessage('Настройки сохранены в Minecraft и Luminants.');
    if(Object.prototype.hasOwnProperty.call(native,'fullscreen'))
     setFullscreenConfirmation({before:baseline.native.fullscreen===true});
   }else setMessage('Настройки не применены. Проверьте значения параметров и повторите попытку.');
   return ok;
  }finally{busy.current=false;}
 };
 controller.current={hasChanges:()=>unsaved||!!fullscreenConfirmation,changesFullscreen:()=>draft.native.fullscreen!==baseline.native.fullscreen,apply,discard};
 useEffect(()=>()=>{controller.current=null;},[controller]);

 // Fullscreen must be explicitly confirmed after changing; the previous mode is restored otherwise.
 useEffect(()=>{
  if(!fullscreenConfirmation)return;
  const timer=window.setTimeout(()=>{
   void submitRef.current({fullscreen:fullscreenConfirmation.before},{});
   setFullscreenConfirmation(null);
  },12000);
  return()=>window.clearTimeout(timer);
 },[fullscreenConfirmation]);

 const resetCategory=()=>{
  setMessage('');
  setDraft(prev=>{
   const native={...prev.native},lobby={...prev.lobby};
   const sections=category==='graphics'?['display','graphics']:category==='controls'?['controls']:category==='audio'?['sound']:[];
   for(const [key,field] of Object.entries(state.nativeOptions?.fields??{})){
    if(sections.includes(field.section))native[key]=field.defaultValue;
   }
   const keys=category==='general'?['reducedMotion']:category==='graphics'?['effectsQuality','lobbyFrameRate','videoEnabled','skinAnimationEnabled']:category==='audio'?['musicEnabled','musicVolume']:[];
   for(const key of keys)lobby[key]=lobbyDefaults[key];
   return {native,lobby};
  });
 };
 const nativeFields=state.nativeOptions?.fields??{};
 const nativeBySection=(section:NativeOptionField['section'])=>Object.entries(nativeFields).filter(([,field])=>field.section===section);
 const renderNative=(section:NativeOptionField['section'])=>{
  const entries=nativeBySection(section);
  return entries.length?entries.map(([key,field])=><NativeRow key={key} name={key} field={field} value={draft.native[key]??field.value} onChange={value=>editNative(key,value)}/>)
  :<p className='settings-unavailable'>Нативные параметры доступны после запуска Minecraft через Luminants Launcher.</p>;
 };
 const lobbyToggle=(key:string,name:string,description?:string)=><SettingRow name={name} description={description}><Toggle value={draft.lobby[key]===true} disabled={preview} onChange={value=>editLobby(key,value)}/></SettingRow>;

 return <section className='settings-shell'>
  <div className='settings-heading'><div><h1>Настройки</h1><p>Параметры Minecraft и интерфейса Luminants</p></div><button type='button' onClick={onClose} aria-label='Закрыть настройки'>Закрыть ✕</button></div>
  <SettingsNavigation category={category} onChange={setCategory}/>
  <div className='settings-scroll'>
   {category==='general'?<SettingsGroup title='Интерфейс Luminants'>
    {lobbyToggle('reducedMotion','Упрощённые анимации','Сокращает движения и переходы интерфейса')}
   </SettingsGroup>:null}
   {category==='controls'?<SettingsGroup title='Мышь и управление'>{renderNative('controls')}</SettingsGroup>:null}
   {category==='graphics'?<>
    <SettingsGroup title='Экран'>{renderNative('display')}</SettingsGroup>
    <SettingsGroup title='Графика Minecraft'>{renderNative('graphics')}</SettingsGroup>
    <SettingsGroup title='Лобби Luminants' description='Эти параметры не изменяют игровой FPS и другие настройки мира.'>
     <SettingRow name='Частота кадров в лобби'><select value={Number(draft.lobby.lobbyFrameRate??60)} disabled={preview} aria-label='Лимит FPS лобби' onChange={event=>editLobby('lobbyFrameRate',Number(event.target.value))}>
      {lobbyFrameRates.map(rate=><option key={rate} value={rate}>{rate} FPS</option>)}
     </select></SettingRow>
     {state.performance?<div className='settings-frame-diagnostics'>
      <span>CEF: {state.performance.browserFrameLimit==null?'ожидание подтверждения':state.performance.browserFrameLimit+' FPS подтверждено'} · Фактически: {state.performance.cefPaintFps==null?'—':state.performance.cefPaintFps.toFixed(1)+' кадр/с'} · Minecraft: {state.performance.minecraftFps??'—'} FPS</span>
      {state.performance.browserFrameLimit!=null&&state.performance.browserTargetFrameLimit!==state.performance.browserFrameLimit?<strong>Текущая сборка MCEF ограничила частоту до {state.performance.browserFrameLimit} FPS.</strong>:null}
     </div>:null}
     {lobbyToggle('videoEnabled','Видеофон','При отключении останавливается декодирование WebM')}
     {lobbyToggle('skinAnimationEnabled','Анимация персонажа','Персонаж остаётся доступен для вращения')}
     <SettingRow name='Качество эффектов' description='Высокое качество сейчас использует те же эффекты, что и среднее.'><select value={String(draft.lobby.effectsQuality??'MEDIUM')} disabled={preview} aria-label='Качество эффектов' onChange={event=>editLobby('effectsQuality',event.target.value)}>
      {['LOW','MEDIUM','HIGH'].map(quality=><option key={quality} value={quality}>{labels[quality]}</option>)}
     </select></SettingRow>
    </SettingsGroup>
   </>:null}
   {category==='audio'?<>
    <SettingsGroup title='Звуки Minecraft' description='Ванильная музыка при старте Luminants намеренно выключается.'>{renderNative('sound')}</SettingsGroup>
    <SettingsGroup title='Звук лобби'>
     {lobbyToggle('musicEnabled','Музыка лобби')}
     <SettingRow name='Громкость музыки лобби'><Slider value={Number(draft.lobby.musicVolume??.55)} min={0} max={1} step={.05} disabled={preview||draft.lobby.musicEnabled===false} format={v=>Math.round(v*100)+'%'} onChange={value=>editLobby('musicVolume',value)}/></SettingRow>
    </SettingsGroup>
   </>:null}
  </div>
  <div className='settings-actions'>
   <div className='settings-feedback' aria-live='polite'>{preview?'Предпросмотр: изменение игровых настроек недоступно':message|| (unsaved?'Есть несохранённые изменения':'Все изменения сохранены')}</div>
   <button type='button' disabled={pending||preview} onClick={resetCategory}>Сбросить по умолчанию</button>
   <button type='button' disabled={pending||!unsaved} onClick={discard}>Отмена</button>
   <button type='button' className='settings-apply' disabled={pending||preview||!unsaved} onClick={()=>void apply()}>Применить</button>
  </div>
  {fullscreenConfirmation?<div className='settings-confirm-overlay' role='alertdialog' aria-modal='true' aria-labelledby='fullscreen-confirm-title'>
   <div><h2 id='fullscreen-confirm-title'>Сохранить режим экрана?</h2><p>Если новый режим неудобен, предыдущий автоматически восстановится через 12 секунд.</p>
    <div><button type='button' onClick={()=>discard()}>Вернуть прежний</button><button type='button' className='settings-apply' onClick={()=>setFullscreenConfirmation(null)}>Сохранить режим</button></div>
   </div>
  </div>:null}
 </section>;
}
