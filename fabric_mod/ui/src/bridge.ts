export const MODES = [{id:'vanilla_end_game',name:'Vanilla End Game'},{id:'sumo',name:'Sumo'},{id:'boxing',name:'Boxing'},{id:'uhc',name:'UHC'},{id:'pot_nodebuff',name:'Pot / NoDebuff'}] as const;
export type ModeId=typeof MODES[number]['id'];
export type Tab='play'|'profile'|'leaderboard'|'history'|'settings';
export type Phase='verifying'|'connecting'|'ready'|'reconnecting'|'error';
export interface Rating {modeId:string;elo:number;tier:string;calibrated:boolean;gamesPlayed:number;wins?:number;losses?:number;isLuminant?:boolean}
export interface Palette {base:string;secondary:string;accent:string}
export type SettingValue=boolean|number|string;
export interface NativeOptionField {section:'display'|'graphics'|'controls'|'sound';label:string;kind:'boolean'|'integer'|'number'|'select';value:SettingValue;defaultValue:SettingValue;available:boolean;restartRequired:boolean;min?:number;max?:number;step?:number;choices?:string[]}
export interface RawRating {modeId:string;elo:number;matchesPlayed:number;wins:number;losses:number;tier:{name:string;level:number;cadet?:number;calibrating:boolean;luminant:boolean}}
export function normalizeRating(r?:RawRating):Rating|undefined {return r?{modeId:r.modeId,elo:r.elo,tier:r.tier.calibrating||r.matchesPlayed<10?'CALIBRATION':r.tier.name,calibrated:!r.tier.calibrating&&r.matchesPlayed>=10,gamesPlayed:r.matchesPlayed,wins:r.wins,losses:r.losses,isLuminant:r.tier.luminant}:undefined;}
export interface Performance {minecraftFps?:number;cefPaintFps?:number|null;browserFrameLimit?:number|null;browserTargetFrameLimit?:number|null;windowActive?:boolean;stateVersion?:number}
export interface RawState {phase:Phase;nativePhase?:string;authenticated?:boolean;leaderboardPage?:number;connection?:string;error?:string|{code?:string;message?:string}|null;account?:{nickname:string;countryCode?:string;playerId?:string;createdAt?:string};selectedMode?:string;profile?:{nickname:string;countryCode?:string;playerId?:string;createdAt?:string};ratings?:{items:RawRating[]};currentRating?:RawRating;modes?:{items:{id:string;name:string}[]};leaderboard?:{items:{position?:number;rank:number;nickname:string;elo:number;countryCode?:string;wins?:number;losses?:number;matchesPlayed?:number;winrate?:number;tier?:{name:string;calibrating:boolean}}[];limit?:number;offset?:number;total?:number};history?:{items:{matchId:string;mode:string;result:string;eloDelta?:number;eloBefore?:number|null;eloAfter?:number|null;finishReason?:string|null;finishedAt?:string;startedAt?:string;opponent?:{nickname:string}}[]};selectedTab?:Tab;version?:number;settingsRevision?:number;ratingsStatus?:string;profileStatus?:string;historyStatus?:string;leaderboardStatus?:string;skinUrl?:string;skinModel?:string;season?:{name:string};settings?:{reducedMotion?:boolean;musicVolume?:number;uiVolume?:number;musicEnabled?:boolean;effectsQuality?:string;lobbyFrameRate?:number;videoEnabled?:boolean;skinAnimationEnabled?:boolean};nativeOptions?:{fields:Record<string,NativeOptionField>};performance?:Performance;windowActive?:boolean;backendAvailable?:boolean}
export interface RawState {fullscreenConfirmation?:{id:number;previous:boolean;target:boolean;timeoutMs:number}|null}
export type Action={type:'retry'|'openLauncher'|'exit'|'refresh'}|{type:'setMode';mode:ModeId}|{type:'setLeaderboardPage';page:number}|{type:'setCountry';countryCode:string}|{type:'applyOptions';native:Record<string,SettingValue>;lobby:Record<string,SettingValue>;expectedRevision?:number}|{type:'confirmFullscreen'|'revertFullscreen';id:number};
export const initialState:RawState={phase:'connecting',nativePhase:'INITIALIZING',selectedMode:MODES[0].id};
export const previewState:RawState={phase:'ready',connection:'preview',selectedMode:MODES[0].id,settings:{reducedMotion:false},backendAvailable:false};
export const isPreview=import.meta.env.DEV;

export class NativeBridgeError extends Error {
 constructor(public readonly code:string,message:string){super(message);this.name='NativeBridgeError';}
}
type Command=
 |'state.get'|'performance.get'|'settings.get'|'settings.apply'|'settings.saveTab'|'settings.confirmFullscreen'|'settings.revertFullscreen'
 |'lobby.setMode'|'lobby.setLeaderboardPage'|'profile.setCountry'|'profile.refresh'
 |'backend.retry'|'game.exit'|'launcher.open';
interface QueryRequest {request:string;persistent?:boolean;onSuccess:(result:string)=>void;onFailure:(code:number,message:string)=>void}
type QueryWindow=Window & {
 luminantsQuery?:(request:QueryRequest)=>number;
 luminantsCancelQuery?:(id:number)=>void;
};
type Response<T>={ok:true;data:T}|{ok:false;error:{code:string;message:string}};
const QUERY_TIMEOUT_MS=10_000;

/** JCEF installs this function only in the owned main-frame context. */
function invoke<T>(command:Command,args:Record<string,unknown>={},signal?:AbortSignal):Promise<T>{
 return new Promise((resolve,reject)=>{
  const ipc=window as QueryWindow;
  if(typeof ipc.luminantsQuery!=='function'){
   reject(new NativeBridgeError('IPC_UNAVAILABLE','Нативный интерфейс Minecraft недоступен.'));return;
  }
  if(signal?.aborted){reject(new NativeBridgeError('IPC_CANCELLED','Запрос отменён.'));return;}
  let queryId:number|undefined;
  let settled=false;
  let timer:number|undefined;
  const complete=(callback:()=>void)=>{
   if(settled)return;
   settled=true;
   window.clearTimeout(timer);
   signal?.removeEventListener('abort',abort);
   window.removeEventListener('pagehide',abort);
   callback();
  };
  const cancel=(code:'IPC_CANCELLED'|'IPC_TIMEOUT')=>{
   if(settled)return;
   complete(()=>reject(new NativeBridgeError(code,
    code==='IPC_TIMEOUT'?'Нативная операция не ответила вовремя.':'Запрос отменён.')));
   // A failing native cancel must never leave the caller's promise pending.
   if(queryId!==undefined)try{ipc.luminantsCancelQuery?.(queryId);}catch{/* Chromium may already be closing. */}
  };
  const abort=()=>cancel('IPC_CANCELLED');
  signal?.addEventListener('abort',abort,{once:true});
  window.addEventListener('pagehide',abort,{once:true});
  timer=window.setTimeout(()=>cancel('IPC_TIMEOUT'),QUERY_TIMEOUT_MS);
  try{
   queryId=ipc.luminantsQuery({
    request:JSON.stringify({command,args}),
    onSuccess:raw=>complete(()=>{
     try{
      const result=JSON.parse(raw) as Response<T>;
      if(result.ok===true)resolve(result.data);
      else reject(new NativeBridgeError(result.error?.code??'NATIVE_ERROR',result.error?.message??'Ошибка выполнения команды.'));
     }catch(error){reject(error instanceof NativeBridgeError?error:new NativeBridgeError('INVALID_RESPONSE','Некорректный ответ Minecraft.'));}
    }),
    onFailure:(code,message)=>complete(()=>reject(new NativeBridgeError(
     code===403?'UNTRUSTED_CONTEXT':'IPC_ERROR',
     code===403?'Недоверенный документ интерфейса.':message||'Не удалось выполнить нативный запрос.'
    )))
   });
   if(!settled&&(!Number.isInteger(queryId)||queryId<=0))
    complete(()=>reject(new NativeBridgeError('IPC_ERROR','Chromium отклонил IPC-запрос.')));
  }catch{complete(()=>reject(new NativeBridgeError('IPC_ERROR','Не удалось отправить команду Minecraft.')));}
 });
}

export function decodeState(raw:Record<string,unknown>):RawState {
 const phase=String(raw.phase).toUpperCase();
 const connection=String(raw.connection??'').toUpperCase();
 const normalized:Phase=phase==='ERROR'?'error':connection==='RECONNECTING'||phase==='RECONNECTING'?'reconnecting':phase==='READY'?'ready':/ELYBY|IDENTITY|VERIFY/.test(phase)?'verifying':'connecting';
 return {...raw,phase:normalized,nativePhase:phase,selectedTab:typeof raw.selectedTab==='string'?raw.selectedTab.toLowerCase():undefined} as RawState;
}

function stateResult(promise:Promise<RawState>):Promise<RawState>{
 return promise.then(raw=>decodeState(raw as unknown as Record<string,unknown>));
}
export const native={
 lobby:{
  getState:(signal?:AbortSignal)=>stateResult(invoke<RawState>('state.get',{},signal)),
  getPerformance:()=>invoke<Performance>('performance.get'),
  setMode:(mode:ModeId)=>stateResult(invoke<RawState>('lobby.setMode',{mode})),
  setLeaderboardPage:(page:number)=>stateResult(invoke<RawState>('lobby.setLeaderboardPage',{page}))
 },
 settings:{
  get:()=>stateResult(invoke<RawState>('settings.get')),
  apply:(native:Record<string,SettingValue>,lobby:Record<string,SettingValue>,expectedRevision?:number)=>stateResult(invoke<RawState>('settings.apply',{native,lobby,...(expectedRevision===undefined?{}:{expectedRevision})})),
  confirmFullscreen:(id:number)=>stateResult(invoke<RawState>('settings.confirmFullscreen',{id})),
  revertFullscreen:(id:number)=>stateResult(invoke<RawState>('settings.revertFullscreen',{id})),
  saveTab:(tab:Tab)=>stateResult(invoke<RawState>('settings.saveTab',{tab:tab.toUpperCase()}))
 },
 profile:{
  refresh:()=>stateResult(invoke<RawState>('profile.refresh')),
  setCountry:(countryCode:string)=>stateResult(invoke<RawState>('profile.setCountry',{countryCode}))
 },
 backend:{retry:()=>stateResult(invoke<RawState>('backend.retry'))},
 game:{exit:()=>stateResult(invoke<RawState>('game.exit'))},
 launcher:{open:()=>stateResult(invoke<RawState>('launcher.open'))}
};

export function sendNative(action:Action):Promise<RawState>{
 switch(action.type){
  case 'retry':return native.backend.retry();
  case 'openLauncher':return native.launcher.open();
  case 'exit':return native.game.exit();
  case 'refresh':return native.profile.refresh();
  case 'setMode':return native.lobby.setMode(action.mode);
  case 'setLeaderboardPage':return native.lobby.setLeaderboardPage(action.page);
  case 'setCountry':return native.profile.setCountry(action.countryCode);
  case 'applyOptions':return native.settings.apply(action.native,action.lobby,action.expectedRevision);
  case 'confirmFullscreen':return native.settings.confirmFullscreen(action.id);
  case 'revertFullscreen':return native.settings.revertFullscreen(action.id);
 }
}
export function subscribeNative(
 onStatePatch:(changes:Partial<RawState>,version:number)=>void,
 onPerformance:(performance:Performance)=>void
):()=>void {
 const handler=(event:Event)=>{
  const detail=(event as CustomEvent<{kind?:string;payload?:Record<string,unknown>}>).detail;
  if(!detail?.payload||typeof detail.payload!=='object')return;
  if(detail.kind==='state'&&typeof detail.payload.version==='number'&&detail.payload.changes
     &&typeof detail.payload.changes==='object')
   onStatePatch(detail.payload.changes as Partial<RawState>,detail.payload.version);
  else if(detail.kind==='performance')onPerformance(detail.payload as Performance);
 };
 window.addEventListener('luminants:native',handler);
 return ()=>window.removeEventListener('luminants:native',handler);
}
export function applyPreview(state:RawState,action:Action):RawState {
 switch(action.type){case 'setMode':return {...state,selectedMode:action.mode};default:return state;}
}
