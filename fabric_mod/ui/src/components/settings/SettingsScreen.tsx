import {useEffect,useMemo,useRef,useState,type MutableRefObject} from 'react';
import type {NativeOptionField,RawState,SettingValue} from '../../bridge';
import {Button,Slider as RadixSlider,Switch,Select,Tabs,TabsList,TabsTrigger,TabsContent,ScrollArea,ConfirmDialog,DialogCancel} from '../ui/settings-primitives';
import './settings.css';
import {usePerformance} from './performance-store';

type Category='general'|'controls'|'graphics'|'audio';
type Values=Record<string,SettingValue>;
interface Draft {native:Values;lobby:Values}
export type SettingsResult={ok:true;state:RawState}|{ok:false;code:string;message:string;stateRevision?:number};
export interface SettingsController {hasChanges:()=>boolean;changesFullscreen:()=>boolean;apply:()=>Promise<boolean>;discard:()=>void;isBusy:()=>boolean}
interface Props {
 state:RawState;
 pending:boolean;
 preview:boolean;
 controller:MutableRefObject<SettingsController|null>;
 submit:(native:Values,lobby:Values,expectedRevision?:number)=>Promise<SettingsResult>;
 refreshing:boolean;
 resolveFullscreen:(id:number,confirm:boolean)=>Promise<SettingsResult>;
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
const emptyDraft=():Draft=>({native:{},lobby:{}});
const mergeDraft=(base:Draft,edits:Draft):Draft=>({native:{...base.native,...edits.native},lobby:{...base.lobby,...edits.lobby}});
const dirtyDraft=(base:Draft,edits:Draft):Draft=>({native:changed(base.native,edits.native),lobby:changed(base.lobby,edits.lobby)});
const hasEdits=(draft:Draft)=>Object.keys(draft.native).length+Object.keys(draft.lobby).length>0;


function SettingsNavigation(){return <TabsList className="settings-navigation" aria-label="Категории настроек">{categories.map(entry=><TabsTrigger key={entry.id} value={entry.id}>{entry.label}</TabsTrigger>)}</TabsList>;}

function SettingsGroup({title,description,children}:{title:string;description?:string;children:React.ReactNode}){
 return <section className='settings-group'><div className='settings-group-title'><h2>{title}</h2>{description?<p>{description}</p>:null}</div><div className='settings-rows'>{children}</div></section>;
}

function SettingRow({name,description,children}:{name:string;description?:string;children:React.ReactNode}){
 return <div className='setting-row'><div className='setting-name'><span>{name}</span>{description?<small>{description}</small>:null}</div><div className='setting-control'>{children}</div></div>;
}

function Toggle({value,onChange,disabled=false,label}:{value:boolean;onChange:(value:boolean)=>void;disabled?:boolean;label:string}){return <div className="setting-switch"><Switch checked={value} disabled={disabled} onCheckedChange={onChange} aria-label={label}/><span>{value?'Вкл.':'Выкл.'}</span></div>;}
function Slider({value,min,max,step,onChange,disabled=false,format,label}:{value:number;min:number;max:number;step:number;onChange:(value:number)=>void;disabled?:boolean;format?:(value:number)=>string;label:string}){return <div className="setting-slider"><RadixSlider aria-label={label} min={min} max={max} step={step} value={[value]} disabled={disabled} onValueChange={values=>onChange(values[0])}/><output>{format?format(value):value}</output></div>;}

function NativeRow({name,field,value,onChange,locked}:{name:string;field:NativeOptionField;value:SettingValue;onChange:(value:SettingValue)=>void;locked:boolean}){
 const disabled=locked||!field.available;
 const valueNumber=typeof value==='number'?value:0;
 let control:React.ReactNode;
 if(field.kind==='boolean')control=<Toggle label={field.label} value={value===true} disabled={disabled} onChange={onChange}/>;
 else if(field.kind==='select')control=<Select label={field.label} value={String(value)} disabled={disabled} onValueChange={onChange} options={(field.choices??[]).map(option=>({value:option,label:labels[option]??option,disabled:option==='CUSTOM'}))}/>;
 else {
  const minimum=field.min??0,maximum=field.max??100;
  control=<Slider label={field.label} value={valueNumber} min={minimum} max={maximum} step={field.step??1} disabled={disabled}
   format={v=>name==='gameFps'&&v>=maximum?'Без ограничений':name==='guiScale'&&v===0?'Авто':name.startsWith('volume')?Math.round(v*100)+'%':String(v)}
   onChange={onChange}/>;
 }
 return <SettingRow name={field.label} description={field.restartRequired?'Изменение потребует перезапуска':undefined}>{control}</SettingRow>;
}

function FrameDiagnostics({initial}:{initial:RawState['performance']}){
 const live=usePerformance();const performance=live??initial;
 return <>     {performance?<div className='settings-frame-diagnostics'>
      <span>CEF: {performance.browserFrameLimit==null?'ожидание подтверждения':performance.browserFrameLimit+' FPS подтверждено'} · Фактически: {performance.cefPaintFps==null?'—':performance.cefPaintFps.toFixed(1)+' кадр/с'} · Minecraft: {performance.minecraftFps??'—'} FPS</span>
      {performance.browserFrameLimit!=null&&performance.browserTargetFrameLimit!==performance.browserFrameLimit?<strong>Текущая сборка MCEF ограничила частоту до {performance.browserFrameLimit} FPS.</strong>:null}
     </div>:null}
</>;
}

export function SettingsScreen({state,pending,preview,controller,submit,onClose,refreshing,resolveFullscreen}:Props){
 const [category,setCategory]=useState<Category>('general');
 const [resetOpen,setResetOpen]=useState(false);
 const resetButton=useRef<HTMLButtonElement>(null);
 const baseline=useMemo(()=>sourceDraft(state),[state.nativeOptions,state.settings]);
 const [edits,setEdits]=useState<Draft>(emptyDraft);
 const draft=mergeDraft(baseline,edits);
 const dirty=dirtyDraft(baseline,edits);
 const unsaved=hasEdits(dirty);
 const editRevision=useRef<number|undefined>(undefined);
 const [message,setMessage]=useState('');
 const fullscreenConfirmation=state.fullscreenConfirmation;
 const [working,setWorking]=useState(false);
 const busy=useRef(false);
 const stateRef=useRef(state);stateRef.current=state;
 const locked=pending||working||refreshing||!!fullscreenConfirmation;
 const updateEdits=(update:(previous:Draft)=>Draft)=>{
  if(locked||busy.current)return;
  if(!unsaved)editRevision.current=state.settingsRevision;
  setMessage('');
  setEdits(previous=>dirtyDraft(baseline,update(previous)));
 };
 const editNative=(key:string,value:SettingValue)=>updateEdits(prev=>({...prev,native:{...prev.native,[key]:value}}));
 const editLobby=(key:string,value:SettingValue)=>updateEdits(prev=>({...prev,lobby:{...prev.lobby,[key]:value}}));
 const clearDraft=()=>{setEdits(emptyDraft());editRevision.current=undefined;};
 const settleFullscreen=async(confirm:boolean)=>{
  if(!fullscreenConfirmation||busy.current)return;
  busy.current=true;setWorking(true);
  try{
   const result=await resolveFullscreen(fullscreenConfirmation.id,confirm);
   setMessage(result.ok?(confirm?'Режим экрана сохранён.':'Предыдущий режим экрана восстановлен.'):result.message);
  }finally{busy.current=false;setWorking(false);}
 };
 const discard=()=>{if(busy.current)return;clearDraft();setMessage('');};
 const apply=async():Promise<boolean>=>{
  if(locked||busy.current)return false;
  if(!unsaved)return true;
  busy.current=true;setWorking(true);
  try {
   const result=await submit(dirty.native,dirty.lobby,editRevision.current??state.settingsRevision);
   if(result.ok){
    clearDraft();
    setMessage(preview?'Настройки сохранены в предпросмотре.':'Настройки сохранены в Minecraft и Luminants.');
   }else{
    if(result.code==='STALE_SETTINGS'){editRevision.current=result.stateRevision??stateRef.current.settingsRevision;setMessage('Настройки изменились в Minecraft. Проверьте обновлённые значения и снова нажмите «Применить».');}
    else setMessage('Настройки не применены: '+result.message);
   }
   return result.ok;
  }finally{busy.current=false;setWorking(false);}
 };
 controller.current={hasChanges:()=>unsaved||!!fullscreenConfirmation,changesFullscreen:()=>Object.prototype.hasOwnProperty.call(dirty.native,'fullscreen')||!!fullscreenConfirmation,apply,discard,isBusy:()=>busy.current||pending||!!fullscreenConfirmation};
 useEffect(()=>()=>{controller.current=null;},[controller]);
 const resetCategory=()=>{
  updateEdits(prev=>{
   const native={...prev.native},lobby={...prev.lobby};
   const sections=category==='graphics'?['display','graphics']:category==='controls'?['controls']:category==='audio'?['sound']:[];
   for(const [key,field] of Object.entries(state.nativeOptions?.fields??{})){
    if(!field.available||!sections.includes(field.section))continue;
    const value=field.defaultValue;
    native[key]=typeof value==='number'?Math.min(field.max??value,Math.max(field.min??value,value)):value;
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
  return entries.length?entries.map(([key,field])=><NativeRow key={key} name={key} field={field} value={draft.native[key]??field.value} onChange={value=>editNative(key,value)} locked={locked}/>)
  :<p className='settings-unavailable'>Нативные параметры доступны после запуска Minecraft через Luminants Launcher.</p>;
 };
 const lobbyToggle=(key:string,name:string,description?:string)=><SettingRow name={name} description={description}><Toggle label={name} value={draft.lobby[key]===true} disabled={locked} onChange={value=>editLobby(key,value)}/></SettingRow>;

 return <Tabs value={category} onValueChange={v=>setCategory(v as Category)} className='settings-shell'>
  <div className='settings-heading'><div><h1>Настройки</h1><p>Параметры Minecraft и интерфейса Luminants</p></div><button type='button' onClick={onClose} aria-label='Закрыть настройки'>Закрыть ✕</button></div>
  <SettingsNavigation/>
  <TabsContent key={category} value={category} className='settings-tab-content'><ScrollArea className='settings-scroll'>
   {category==='general'?<SettingsGroup title='Интерфейс Luminants'>
    {lobbyToggle('reducedMotion','Упрощённые анимации','Сокращает движения и переходы интерфейса')}
   </SettingsGroup>:null}
   {category==='controls'?<SettingsGroup title='Мышь и управление'>{renderNative('controls')}</SettingsGroup>:null}
   {category==='graphics'?<>
    <SettingsGroup title='Экран'>{renderNative('display')}</SettingsGroup>
    <SettingsGroup title='Графика Minecraft'>{renderNative('graphics')}</SettingsGroup>
    <SettingsGroup title='Лобби Luminants' description='Эти параметры не изменяют игровой FPS и другие настройки мира.'>
     <SettingRow name='Частота кадров в лобби'><Select value={String(draft.lobby.lobbyFrameRate??60)} disabled={locked} label='Лимит FPS лобби' onValueChange={v=>editLobby('lobbyFrameRate',Number(v))} options={lobbyFrameRates.map(rate=>({value:String(rate),label:rate+' FPS'}))}/></SettingRow>
     <FrameDiagnostics initial={state.performance}/>
     {lobbyToggle('videoEnabled','Видеофон','При отключении останавливается декодирование WebM')}
     {lobbyToggle('skinAnimationEnabled','Анимация персонажа','Персонаж остаётся доступен для вращения')}
     <SettingRow name='Качество эффектов' description='Высокое качество сейчас использует те же эффекты, что и среднее.'><Select value={String(draft.lobby.effectsQuality??'MEDIUM')} disabled={locked} label='Качество эффектов' onValueChange={v=>editLobby('effectsQuality',v)} options={['LOW','MEDIUM','HIGH'].map(value=>({value,label:labels[value]}))}/></SettingRow>
    </SettingsGroup>
   </>:null}
   {category==='audio'?<>
    <SettingsGroup title='Звуки Minecraft' description='Ванильная музыка при старте Luminants намеренно выключается.'>{renderNative('sound')}</SettingsGroup>
    <SettingsGroup title='Звук лобби'>
     {lobbyToggle('musicEnabled','Музыка лобби')}
     <SettingRow name='Громкость музыки лобби'><Slider label="Громкость музыки лобби" value={Number(draft.lobby.musicVolume??.55)} min={0} max={1} step={.05} disabled={locked||draft.lobby.musicEnabled===false} format={v=>Math.round(v*100)+'%'} onChange={value=>editLobby('musicVolume',value)}/></SettingRow>
    </SettingsGroup>
   </>:null}
  </ScrollArea></TabsContent>
  <div className='settings-actions'>
   <div className='settings-feedback' aria-live='polite'>{refreshing?'Обновление настроек…':working?'Применение настроек…':message|| (unsaved?'Есть несохранённые изменения':preview?'Предпросмотр: изменения сохраняются только в этой вкладке браузера':'Все изменения сохранены')}</div>
   <Button ref={resetButton} disabled={locked} onClick={()=>setResetOpen(true)}>Сбросить по умолчанию</Button>
   <Button disabled={locked||!unsaved} onClick={discard}>Отмена</Button>
   <Button variant='default' disabled={locked||!unsaved} onClick={()=>void apply()}>Применить</Button>
  </div>
  <ConfirmDialog open={resetOpen} onOpenChange={setResetOpen} title="Сбросить настройки категории?" description="Будут восстановлены значения по умолчанию только для выбранной категории. Чтобы сохранить изменения, нажмите «Применить»." onCloseAutoFocus={event=>{event.preventDefault();resetButton.current?.focus();}}><DialogCancel asChild><Button>Отмена</Button></DialogCancel><Button variant="default" disabled={locked} onClick={()=>{resetCategory();setResetOpen(false);}}>Сбросить</Button></ConfirmDialog>
  <ConfirmDialog open={!!fullscreenConfirmation} onOpenChange={open=>{if(!open)void settleFullscreen(false);}} title="Сохранить режим экрана?" description="Предыдущий режим автоматически восстановится через 12 секунд."><DialogCancel asChild><Button disabled={working} onClick={()=>void settleFullscreen(false)}>Вернуть прежний</Button></DialogCancel><Button disabled={working} variant="default" onClick={()=>void settleFullscreen(true)}>Сохранить режим</Button></ConfirmDialog>
 </Tabs>;
}
