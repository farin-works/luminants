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
export interface RawState {phase:Phase;nativePhase?:string;authenticated?:boolean;leaderboardPage?:number;connection?:string;error?:string|{code?:string;message?:string}|null;account?:{nickname:string;countryCode?:string;playerId?:string;createdAt?:string};selectedMode?:string;profile?:{nickname:string;countryCode?:string;playerId?:string;createdAt?:string};ratings?:{items:RawRating[]};currentRating?:RawRating;modes?:{items:{id:string;name:string}[]};leaderboard?:{items:{position?:number;rank:number;nickname:string;elo:number;countryCode?:string;wins?:number;losses?:number;matchesPlayed?:number;winrate?:number;tier?:{name:string;calibrating:boolean}}[];limit?:number;offset?:number;total?:number};history?:{items:{matchId:string;mode:string;result:string;eloDelta?:number;eloBefore?:number|null;eloAfter?:number|null;finishReason?:string|null;finishedAt?:string;startedAt?:string;opponent?:{nickname:string}}[]};selectedTab?:Tab;playerRotation?:number;version?:number;ratingsStatus?:string;profileStatus?:string;historyStatus?:string;leaderboardStatus?:string;skinUrl?:string;skinModel?:string;season?:{name:string};settings?:{reducedMotion?:boolean;musicVolume?:number;uiVolume?:number;musicEnabled?:boolean;effectsQuality?:string;lobbyFrameRate?:number;videoEnabled?:boolean;skinAnimationEnabled?:boolean};nativeOptions?:{fields:Record<string,NativeOptionField>};performance?:{minecraftFps?:number;cefPaintFps?:number|null;browserFrameLimit?:number|null;browserTargetFrameLimit?:number};windowActive?:boolean;backendAvailable?:boolean;playerPreview?:{native?:boolean;palette?:Palette}}
export type Action={type:'retry'|'openLauncher'|'exit'|'refresh'|'resetPlayerRotation'}|{type:'setMode';mode:ModeId}|{type:'setTab';tab:Tab}|{type:'setCountry';countryCode:string}|{type:'setSetting';key:string;value:SettingValue}|{type:'applyOptions';native:Record<string,SettingValue>;lobby:Record<string,SettingValue>}|{type:'rotatePlayer';delta:number}|{type:'setLeaderboardPage';page:number};
export const initialState:RawState={phase:'connecting',nativePhase:'INITIALIZING',selectedMode:MODES[0].id};
export const previewState:RawState={phase:'ready',connection:'preview',selectedMode:MODES[0].id,settings:{reducedMotion:false},backendAvailable:false};
export const isPreview=import.meta.env.DEV;
// An ephemeral, per-screen anti-CSRF token, not an Ely.by or backend credential.
// Acquired via authenticated /api/state, never stored or put in the URL.
let actionToken:string|null=null;
export async function requestState(action?:Action,signal?:AbortSignal):Promise<RawState>{
 if(action&&!actionToken)await requestState(undefined,signal);
 if(action&&!actionToken)throw new Error('Локальный интерфейс: отсутствует подтверждение действия');
 const response=await fetch(action?'./api/action':'./api/state',{
  method:action?'POST':'GET',
  headers:action?{'Content-Type':'application/json','X-Luminants-Action-Token':actionToken!}:undefined,
  body:action?JSON.stringify(action.type==='setTab'?{...action,tab:action.tab.toUpperCase()}:action):undefined,
  credentials:'same-origin',cache:'no-store',signal
 });
 if(response.status===403)actionToken=null;
 if(!response.ok)throw new Error('Локальный интерфейс: HTTP '+response.status);
 if(!action){
  const token=response.headers.get('X-Luminants-Action-Token');
  actionToken=token&&/^[A-Za-z0-9_-]{43}$/.test(token)?token:null;
 }
 const raw=await response.json();
 if(action&&raw.ok===true)return requestState(undefined,signal);
 const state=decodeState(raw);
 if(!['verifying','connecting','ready','reconnecting','error'].includes(state.phase))throw new Error('Некорректное состояние интерфейса');
 return state;
}
export function decodeState(raw:Record<string,unknown>):RawState {
 const phase=String(raw.phase).toUpperCase();
 const connection=String(raw.connection??'').toUpperCase();
 const normalized:Phase=phase==='ERROR'?'error':connection==='RECONNECTING'||phase==='RECONNECTING'?'reconnecting':phase==='READY'?'ready':/ELYBY|IDENTITY|VERIFY/.test(phase)?'verifying':'connecting';
 return {...raw,phase:normalized,nativePhase:phase,selectedTab:typeof raw.selectedTab==='string'?raw.selectedTab.toLowerCase():undefined} as RawState;
}
export function applyPreview(state:RawState,action:Action):RawState {
 switch(action.type){case 'setMode':return {...state,selectedMode:action.mode};case 'setSetting':return {...state,settings:{...state.settings,[action.key]:action.value}};default:return state;}
}
