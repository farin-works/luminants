import React,{lazy,Suspense,useEffect,useReducer,useRef,useState} from 'react';
import {createRoot} from 'react-dom/client';
import {Swords,Shield,Target,Heart,FlaskConical,Settings,User,ChartNoAxesColumnIncreasing,History,LogOut,RefreshCw} from 'lucide-react';
import {LoadingOverlay} from '../../../temps/src/LuminantsMotion.jsx';
import logo from '../../../assets/Luminants_logo.svg';
import {MODES,initialState,previewState,isPreview,native,sendNative,subscribeNative,decodeState,applyPreview,normalizeRating,NativeBridgeError,type Action,type Tab,type RawState} from './bridge';
const SkinPreview=lazy(()=>import('./skin').then(module=>({default:module.SkinPreview})));
import {LobbyVideoBackground} from './LobbyVideoBackground';
import {publishPerformance} from './components/settings/performance-store';
import {mockSettings,applyMockSettings,resolveMockFullscreen} from './components/settings/preview';
import {Button,ConfirmDialog,DialogCancel} from './components/ui/settings-primitives';
import {SettingsScreen,type SettingsController,type SettingsResult} from './components/settings/SettingsScreen';
import {connectionStatus,hasVerifiedLobby,initialStartup,transitionStartup} from './startup';
import '../../../luminants-design-kit/src/styles/luminants.tokens.css';
import './style.css';
const nav=[['play','Играть',Swords],['profile','Профиль',User],['leaderboard','Рейтинг',ChartNoAxesColumnIncreasing],['history','История',History],['settings','Настройки',Settings]] as const;
const icons=[Swords,Shield,Target,Heart,FlaskConical];
const tiers=['cadet','debutant','aspirant','contender','duelist','combatant','resonant','radiant','luminant'] as const;
const names:Record<string,string>={CADET:'Курсант',DEBUTANT:'Дебютант',ASPIRANT:'Аспирант',CONTENDER:'Претендент',DUELIST:'Дуэлянт',COMBATANT:'Комбатант',RESONANT:'Резонант',RADIANT:'Радиант',LUMINANT:'Люминант',CALIBRATION:'Калибровка'};
function date(value?:string){if(!value)return '—';const d=new Date(value);return Number.isFinite(d.getTime())?d.toLocaleDateString('ru-RU'):'—';}
function flag(code?:string){return code&&/^[A-Z]{2}$/.test(code)?String.fromCodePoint(...[...code].map(c=>127397+c.charCodeAt(0))):'';}
function winrate(w?:number,l?:number){return w!==undefined&&l!==undefined&&w+l>0?((w/(w+l))*100).toFixed(1)+'%':'—';}
const resultNames:Record<string,string>={WIN:'Победа',LOSS:'Поражение',DRAW:'Ничья',CANCELLED:'Отмена',TECHNICAL_FAILURE:'Технический сбой',TECHNICAL_WIN:'Техническая победа',TECHNICAL_LOSS:'Техническое поражение'};
function resultName(r?:string){return r?resultNames[r.toUpperCase()]??r:'—';}
function useSystemReducedMotion(){
 const [reduced,setReduced]=useState(()=>window.matchMedia?.('(prefers-reduced-motion: reduce)').matches??false);
 useEffect(()=>{const query=window.matchMedia?.('(prefers-reduced-motion: reduce)');if(!query)return;const update=()=>setReduced(query.matches);update();query.addEventListener('change',update);return()=>query.removeEventListener('change',update);},[]);
 return reduced;
}
function App(){
 const [state,setState]=useState<RawState>(isPreview?mockSettings(previewState):initialState),[tab,setTab]=useState<Tab>('play'),[nativeError,setNativeError]=useState(''),[initialIpcFailed,setInitialIpcFailed]=useState(false),[pending,setPending]=useState(false),[panel,setPanel]=useState(isPreview),[demo,setDemo]=useState<number>(),[country,setCountry]=useState(''),[rotation,setRotation]=useState(0);
 const [startup,dispatchStartup]=useReducer(transitionStartup,isPreview,initialStartup);
 const [worldPhase,setWorldPhase]=useState<'idle'|'requesting'|'loading'>('idle');
 const worldBusy=useRef(false);
 const mockWorld=useRef({calls:0,delayMs:200,nextFailure:''});
 const [dismissedWorldError,setDismissedWorldError]=useState<string|null>(null);
 const systemReduced=useSystemReducedMotion();
 const reduced=!!state.settings?.reducedMotion||systemReduced;
 const nativeReady=hasVerifiedLobby(state);
 const connection=connectionStatus(state,false,startup.hasShownLobby);
 const authBlocked=state.phase==='error'&&/AUTH|SESSION|ACCOUNT|ELYBY|IDENTITY/.test((typeof state.error==='object'&&state.error?.code||'').toUpperCase());
 const offlineUi=!isPreview&&!authBlocked&&startup.hasShownLobby&&startup.stage==='error';
 const lobbyInteractive=(startup.stage==='ready'&&(isPreview||nativeReady))||offlineUi;
 const busy=useRef(false);
 const settingsController=useRef<SettingsController|null>(null);
 const [leaveTarget,setLeaveTarget]=useState<Tab|null>(null);
 const [refreshingSettings,setRefreshingSettings]=useState(false);
 const stateRef=useRef(state);stateRef.current=state;
 const [announcedVersion,setAnnouncedVersion]=useState<number>();
 const mockDelay=useRef(0);
 useEffect(()=>{
  if(isPreview){
   // Dev-only test seam: emulate an external settings change without invoking Minecraft.
   const onMockSettings=(event:Event)=>{const detail=(event as CustomEvent<{native?:Record<string,import('./bridge').SettingValue>;lobby?:Record<string,import('./bridge').SettingValue>}>).detail;if(detail)setState(prev=>applyMockSettings(prev,detail.native??{},detail.lobby??{}));};
   const onMockPerformance=(event:Event)=>{const detail=(event as CustomEvent<import('./bridge').Performance>).detail;if(detail){publishPerformance(detail);if(detail.windowActive!==undefined)setState(prev=>prev.windowActive===detail.windowActive?prev:{...prev,windowActive:detail.windowActive});}};
   const testWindow=window as Window&{__luminantsTest?:{getState:()=>RawState;setApplyDelay:(ms:number)=>void;updateSettings:(native?:Record<string,import('./bridge').SettingValue>,lobby?:Record<string,import('./bridge').SettingValue>)=>void;publishPerformance:(performance:import('./bridge').Performance)=>void;worldCalls:()=>number;setWorldDelay:(ms:number)=>void;failNextWorld:(message:string)=>void;resetWorld:()=>void}};
   testWindow.__luminantsTest={getState:()=>stateRef.current,setApplyDelay:ms=>{mockDelay.current=Math.max(0,Math.min(ms,10000));},updateSettings:(native,lobby)=>window.dispatchEvent(new CustomEvent('luminants:mock-settings',{detail:{native,lobby}})),publishPerformance:performance=>window.dispatchEvent(new CustomEvent('luminants:mock-performance',{detail:performance})),worldCalls:()=>mockWorld.current.calls,setWorldDelay:ms=>{mockWorld.current.delayMs=Math.max(0,Math.min(ms,10000));},failNextWorld:message=>{mockWorld.current.nextFailure=message;},resetWorld:()=>{worldBusy.current=false;busy.current=false;setPending(false);setWorldPhase('idle');setNativeError('');setState(prev=>({...prev,testWorldPending:false,testWorldError:null}));}};
   window.addEventListener('luminants:mock-settings',onMockSettings);window.addEventListener('luminants:mock-performance',onMockPerformance);
   return()=>{delete testWindow.__luminantsTest;window.removeEventListener('luminants:mock-settings',onMockSettings);window.removeEventListener('luminants:mock-performance',onMockPerformance);};
  }
  const ctl=new AbortController();
  const accept=(next:RawState)=>setState(prev=>(next.version??0)<(prev.version??0)?prev:next);
  const unsubscribe=subscribeNative((changes,version)=>setState(prev=>
   version<(prev.version??0)?prev:decodeState({...prev,...changes,version} as Record<string,unknown>)
  ),perf=>{publishPerformance(perf);if(perf.windowActive!==undefined)setState(prev=>prev.windowActive===perf.windowActive?prev:{...prev,windowActive:perf.windowActive});if(perf.stateVersion!==undefined&&perf.stateVersion>(stateRef.current.version??0))setAnnouncedVersion(prev=>Math.max(prev??0,perf.stateVersion!));});
  void native.lobby.getState(ctl.signal).then(next=>{accept(next);setInitialIpcFailed(false);})
   .catch(e=>{if(!ctl.signal.aborted){setInitialIpcFailed(true);setNativeError(e instanceof Error?e.message:'Нативный IPC недоступен');}});
  return()=>{ctl.abort();unsubscribe();};
 },[]);
 // Java events carry state revisions; only recover by snapshot if a patch was
 // missed. Normal UI interactions remain event-driven with no full-state poll.
 useEffect(()=>{
  const announced=announcedVersion;
  if(isPreview||announced===undefined||announced<=(state.version??0)||initialIpcFailed)return;
  const ctl=new AbortController();
  void native.lobby.getState(ctl.signal).then(next=>{
   setState(prev=>(next.version??0)>(prev.version??0)?next:prev);
  }).catch(e=>{
   if(!ctl.signal.aborted)setNativeError(e instanceof Error?e.message:'Не удалось обновить состояние Minecraft');
  });
  return()=>ctl.abort();
 },[announcedVersion,state.version,initialIpcFailed]);
 useEffect(()=>{const f=(e:KeyboardEvent)=>{if(e.key==='F9'){e.preventDefault();setPanel(v=>!v);} };window.addEventListener('keydown',f);return()=>window.removeEventListener('keydown',f);},[]);
 useEffect(()=>{if(isPreview)return;dispatchStartup({type:'connection',status:connection});},[connection]);
 useEffect(()=>{
  if(isPreview||startup.hasShownLobby||startup.stage!=='loading'||!startup.loaderEntered||startup.minimumAuthorizationElapsed)return;
  // The initial authorization screen stays visible for at least four full seconds,
  // even if the backend has already verified the player.
  const timer=window.setTimeout(()=>dispatchStartup({type:'authorization-minimum-elapsed'}),4000);
  return()=>window.clearTimeout(timer);
 },[startup.stage,startup.loaderEntered,startup.minimumAuthorizationElapsed,startup.hasShownLobby]);
 async function submitSettings(nativeValues:Record<string,import('./bridge').SettingValue>,lobbyValues:Record<string,import('./bridge').SettingValue>,expectedRevision?:number):Promise<SettingsResult>{
  if(busy.current)return {ok:false,code:'BUSY',message:'Другая команда ещё выполняется.'};
  busy.current=true;setPending(true);
  try{
   if(isPreview&&mockDelay.current>0)await new Promise(resolve=>window.setTimeout(resolve,mockDelay.current));
   const next=isPreview?applyMockSettings(stateRef.current,nativeValues,lobbyValues,expectedRevision):await native.settings.apply(nativeValues,lobbyValues,expectedRevision);
   setState(prev=>(next.version??0)<(prev.version??0)?prev:next);setNativeError('');return {ok:true,state:next};
  }catch(e){
   const code=e instanceof NativeBridgeError?e.code:'NATIVE_ERROR';
   let stateRevision=stateRef.current.settingsRevision;
   if(!isPreview){try{const next=await native.settings.get();stateRevision=next.settingsRevision;setState(prev=>(next.version??0)<(prev.version??0)?prev:next);}catch{/* Keep the draft if refresh fails. */}}
   return {ok:false,code,message:e instanceof Error?e.message:'Нативная команда не выполнена',stateRevision};
  }finally{busy.current=false;setPending(false);}
 }
 async function resolveFullscreen(id:number,confirm:boolean):Promise<SettingsResult>{
  if(busy.current)return {ok:false,code:'BUSY',message:'Другая команда ещё выполняется.'};
  busy.current=true;setPending(true);
  try{
   const next=isPreview?resolveMockFullscreen(stateRef.current,id,confirm):await (confirm?native.settings.confirmFullscreen(id):native.settings.revertFullscreen(id));
   setState(prev=>(next.version??0)<(prev.version??0)?prev:next);return {ok:true,state:next};
  }catch(e){return {ok:false,code:e instanceof NativeBridgeError?e.code:'NATIVE_ERROR',message:e instanceof Error?e.message:'Не удалось изменить режим экрана'};}
  finally{busy.current=false;setPending(false);}
 }
 useEffect(()=>{const guard=state.fullscreenConfirmation;if(!isPreview||!guard)return;const timer=window.setTimeout(()=>setState(prev=>resolveMockFullscreen(prev,guard.id,false)),guard.timeoutMs);return()=>window.clearTimeout(timer);},[state.fullscreenConfirmation]);
 async function send(action:Action):Promise<boolean>{
  if(isPreview){setState(s=>action.type==='applyOptions'?applyMockSettings(s,action.native,action.lobby):applyPreview(s,action));return true;}
  if(busy.current)return false;
  busy.current=true;setPending(true);
  try{
   const next=await sendNative(action);
   setState(prev=>(next.version??0)<(prev.version??0)?prev:next);
   setNativeError('');
   return true;
  }
  catch(e){
   if(action.type==='applyOptions'&&e instanceof NativeBridgeError&&e.code==='VALIDATION_ERROR')return false;
   setNativeError(e instanceof Error?e.message:'Нативная команда не выполнена');
   return false;
  }
  finally{busy.current=false;setPending(false);}
 }
 async function startTestWorld(){
  if(worldBusy.current||busy.current||!lobbyInteractive||tab!=='play'||(!isPreview&&!nativeReady))return;
  worldBusy.current=true;
  busy.current=true;
  setPending(true);
  setWorldPhase('requesting');
  setNativeError('');
  setDismissedWorldError(null);
  try{
   const next=isPreview?await (async()=>{
    mockWorld.current.calls++;
    const failure=mockWorld.current.nextFailure;
    mockWorld.current.nextFailure='';
    await new Promise<void>(resolve=>window.setTimeout(resolve,mockWorld.current.delayMs));
    if(failure)throw new Error(failure);
    return {...stateRef.current,testWorldPending:true};
   })():await native.game.startTestWorld();
   if(next.testWorldPending!==true)throw new Error('Minecraft не подтвердил создание мира.');
   setState(prev=>(next.version??0)<(prev.version??0)?prev:next);
   // Java reserves the world first, then launches from a later client tick.
   // Keep the Chromium page alive until its IPC result has reached this callback.
   setWorldPhase('loading');
  }catch(e){
   worldBusy.current=false;
   busy.current=false;
   setPending(false);
   setWorldPhase('idle');
   setNativeError('Не удалось создать тестовый мир: '+(e instanceof Error?e.message:'неизвестная ошибка'));
  }
 }
 useEffect(()=>{
  if(isPreview||worldPhase!=='loading'||state.testWorldPending!==false||!state.testWorldError)return;
  worldBusy.current=false;
  busy.current=false;
  setPending(false);
  setWorldPhase('idle');
  setNativeError('Не удалось создать тестовый мир: '+state.testWorldError);
 },[worldPhase,state.testWorldPending,state.testWorldError]);
 const selected=(MODES.find(m=>m.id===state.selectedMode)??MODES[0]);const rating=normalizeRating(state.currentRating?.modeId===selected.id?state.currentRating:state.ratings?.items?.find(r=>r.modeId===selected.id));const profile=state.profile??state.account;const currentTab=tab;
 const page=state.leaderboardPage??Math.floor((state.leaderboard?.offset??0)/30);const rows=state.leaderboard?.items??[];const canNext=state.leaderboard?.total!==undefined?(page+1)*30<state.leaderboard.total:rows.length===30;
 const navigate=(t:Tab)=>setTab(t);
 useEffect(()=>{if(isPreview||currentTab!=='settings')return;let active=true;setRefreshingSettings(true);void native.settings.get().then(next=>{if(active)setState(prev=>(next.version??0)<(prev.version??0)?prev:next);}).catch(e=>{if(active)setNativeError(e instanceof Error?e.message:'Не удалось обновить настройки');}).finally(()=>{if(active)setRefreshingSettings(false);});return()=>{active=false;setRefreshingSettings(false);};},[currentTab]);
 const go=(t:Tab)=>{
  if(!lobbyInteractive||worldBusy.current)return;
  if(currentTab==='settings'&&t!=='settings'&&settingsController.current?.isBusy())return;
  if(currentTab==='settings'&&t!=='settings'&&settingsController.current?.hasChanges()){setLeaveTarget(t);return;}
  navigate(t);
 };
 useEffect(()=>{const onEscape=(event:KeyboardEvent)=>{if(event.key==='Escape'&&!event.defaultPrevented&&!document.querySelector('[role=alertdialog], [role=listbox]')&&lobbyInteractive&&currentTab!=='play'){event.preventDefault();go('play');}};window.addEventListener('keydown',onEscape);return()=>window.removeEventListener('keydown',onEscape);},[currentTab,lobbyInteractive]);
 const empty=(status:string|undefined,label:string)=> <p className="empty">{status==='LOADING'?'Загрузка…':status==='ERROR'?'Не удалось загрузить данные. Нажмите «Обновить».':status==='READY'||status==='EMPTY'?label:'Данные пока недоступны'}</p>;
 const loadingActive=!offlineUi&&(startup.stage==='loading'||startup.stage==='reconnecting');
 const showContent=startup.hasShownLobby&&(startup.stage==='ready'||startup.stage==='reconnecting'||startup.stage==='leaving-loading'||offlineUi);
 const authMessage=(typeof state.error==='string'?state.error:state.error?.message)||'Не удалось подтвердить сессию Luminants';
 const [loadingTitle,loadingDescription]=startup.hasShownLobby&&startup.stage==='reconnecting'?['СОЕДИНЕНИЕ ПОТЕРЯНО','ПЕРЕПОДКЛЮЧЕНИЕ К ПЛАТФОРМЕ']:['АВТОРИЗАЦИЯ','ПРОВЕРКА СЕССИИ'];
 const worldError=state.testWorldError&&dismissedWorldError!==state.testWorldError?state.testWorldError:null;
 const nativeNotice=(nativeError&&!initialIpcFailed||worldError||!state.backendAvailable&&!isPreview&&offlineUi)?<div className="native-notice" role="status">
  {nativeError&&!initialIpcFailed?'Ошибка нативного интерфейса: '+nativeError:worldError?'Не удалось создать тестовый мир: '+worldError:'Платформа временно недоступна. Локальные настройки Minecraft работают автономно.'}
  {nativeError||worldError?<button type="button" onClick={()=>{setNativeError('');if(worldError)setDismissedWorldError(worldError);}} aria-label="Скрыть уведомление">✕</button>:null}
 </div>:null;
 return <div className={'app '+(reduced?' reduced':'')+(state.settings?.effectsQuality==='LOW'?' effects-low':'')} data-startup={startup.stage}>
 <div className="lobby-video-layer" aria-hidden="true"><LobbyVideoBackground revealed={startup.stage==='revealing'||startup.revealed} cinematic={startup.cinematicStarted} reducedMotion={reduced} enabled={state.settings?.videoEnabled!==false} paused={state.windowActive===false||worldPhase!=='idle'} onReady={()=>dispatchStartup({type:'video-ready'})} onRevealComplete={()=>dispatchStartup({type:'reveal-complete'})} onCinematicComplete={()=>dispatchStartup({type:'cinematic-complete'})}/></div>
 <div className={'lobby-surface'+(showContent?' is-visible':'')} inert={!lobbyInteractive||worldPhase!=='idle'} aria-hidden={!lobbyInteractive||worldPhase!=='idle'}>
 <header><img src={logo} alt="Luminants"/><nav aria-label="Разделы">{nav.map(([id,label,Icon])=><button key={id} aria-current={currentTab===id?'page':undefined} className={currentTab===id?'selected':''} onClick={()=>go(id)}><Icon size={17}/>{label}</button>)}</nav><div className="header-actions"><span className="connection">{isPreview?'PREVIEW':state.phase==='ready'&&state.backendAvailable?'Подключено':state.connection??'Подключение'}</span><button aria-label="Выйти" title="Выйти" onClick={()=>void send({type:'exit'})}><LogOut size={20}/></button></div></header>{nativeNotice}
 {currentTab==='settings'?
 <main className="main-settings"><div className="settings-view"><SettingsScreen state={state} pending={pending} preview={isPreview} controller={settingsController} submit={submitSettings} resolveFullscreen={resolveFullscreen} refreshing={refreshingSettings} onClose={()=>go('play')}/></div></main>
 :<>
 <main><aside className="modes"><h1>Дисциплины</h1>{MODES.map((m,i)=>{const Icon=icons[i];return <button key={m.id} className={selected.id===m.id?'mode selected':'mode'} disabled={pending} onClick={()=>void send({type:'setMode',mode:m.id})}><Icon size={22}/><span>{m.name}</span><small>1v1</small></button>;})}<div className="season">{state.season?.name??'Сезон —'}</div></aside>
 {currentTab==='play'?<><section className="arena"><div className="identity"><strong>{profile?.nickname??'Игрок'}</strong><span>{selected.name}</span></div>{state.skinUrl&&lobbyInteractive&&worldPhase==='idle'?<Suspense fallback={null}><SkinPreview skinRevision={profile?.playerId??profile?.nickname} url={state.skinUrl} skinModel={state.skinModel?.toLowerCase()} rotation={rotation} onRotate={delta=>setRotation(value=>(value+delta+360)%360)} onReset={()=>setRotation(0)} animated={state.settings?.skinAnimationEnabled!==false} frameRate={state.settings?.lobbyFrameRate??60} windowActive={state.windowActive!==false}/></Suspense>:null}</section><aside className="summary"><span className="eyebrow">Рейтинг режима</span><h2>{rating?(!rating.calibrated?'Калибровка':names[rating.tier]??rating.tier):'Нет данных'}</h2><div className="elo">{rating?.elo??'—'} <small>Elo</small></div>{rating&&!rating.calibrated?<><p>Калибровка: {rating.gamesPlayed} / 10</p><progress max={10} value={rating.gamesPlayed}/></>:null}<dl><dt>Матчи</dt><dd>{rating?.gamesPlayed??'—'}</dd><dt>Победы</dt><dd>{rating?.wins??'—'}</dd><dt>Поражения</dt><dd>{rating?.losses??'—'}</dd><dt>Винрейт</dt><dd>{winrate(rating?.wins,rating?.losses)}</dd></dl><div className="recent"><span>Последние матчи</span><div>{state.history?.items?.slice(0,5).map(r=><span key={r.matchId} title={resultName(r.result)} className={'result '+(r.result??'').toLowerCase()}>{resultName(r.result)}</span>)??'—'}</div>{state.history?.items?.length===0?'—':null}</div></aside></>:
 <section className="detail"><div className="detail-title"><h1>{nav.find(n=>n[0]===currentTab)?.[1]}</h1><button disabled={pending||isPreview} onClick={()=>void send({type:'refresh'})}><RefreshCw size={17}/> Обновить</button></div>
 {currentTab==='profile'?<><div className="profile-overview"><div><h2>{profile?.nickname??'Профиль недоступен'}</h2><p>Страна: {flag(profile?.countryCode)} {profile?.countryCode??'Не указана'}</p><p>Регистрация: {date(profile?.createdAt)}</p><p>ID игрока: {profile?.playerId??'—'}</p></div><div className="profile-avatar">{state.skinUrl&&lobbyInteractive&&worldPhase==='idle'?<Suspense fallback={null}><SkinPreview skinRevision={profile?.playerId??profile?.nickname} url={state.skinUrl} skinModel={state.skinModel?.toLowerCase()} rotation={rotation} onRotate={delta=>setRotation(value=>(value+delta+360)%360)} onReset={()=>setRotation(0)} animated={state.settings?.skinAnimationEnabled!==false} frameRate={state.settings?.lobbyFrameRate??60} windowActive={state.windowActive!==false}/></Suspense>:null}</div></div><form onSubmit={e=>{e.preventDefault();void send({type:'setCountry',countryCode:country.toUpperCase()});}}><label>Код страны <input value={country} onChange={e=>setCountry(e.target.value)} maxLength={2} pattern="[A-Za-z]{2}" placeholder="KG" required/></label><button disabled={pending||isPreview}>Сохранить</button></form><h2>Рейтинги</h2>{state.ratings?.items?.length?<table><thead><tr><th>Дисциплина</th><th>Elo</th><th>Тир</th><th>Винрейт</th></tr></thead><tbody>{state.ratings.items.map(r=><tr key={r.modeId}><td>{MODES.find(m=>m.id===r.modeId)?.name??r.modeId}</td><td>{r.elo}</td><td>{r.tier.calibrating||r.matchesPlayed<10?'Калибровка':names[r.tier.name]??r.tier.name}</td><td>{winrate(r.wins,r.losses)}</td></tr>)}</tbody></table>:empty(state.ratingsStatus??(state.ratings?'READY':undefined),'Рейтингов пока нет')}</>:null}
 {currentTab==='leaderboard'?<>{(state.leaderboard?.items?.length?<table><thead><tr><th>Место</th><th>Игрок</th><th>Elo</th><th>Тир</th><th>Победы</th><th>Винрейт</th></tr></thead><tbody>{state.leaderboard.items.map(r=><tr key={r.rank+':'+r.nickname}><td>{r.position??r.rank}</td><td>{flag(r.countryCode)} {r.nickname}</td><td>{r.elo}</td><td>{r.tier?(r.tier.calibrating|| (r.matchesPlayed!==undefined&&r.matchesPlayed<10)?'Калибровка':names[r.tier.name]??r.tier.name):'—'}</td><td>{r.wins??'—'}</td><td>{winrate(r.wins,r.losses)}</td></tr>)}</tbody></table>:empty(state.leaderboardStatus??(state.leaderboard?'READY':undefined),'В этом режиме пока нет участников рейтинга'))}<div className="pagination"><button disabled={pending||state.leaderboardStatus==='LOADING'||page===0||isPreview} onClick={()=>void send({type:'setLeaderboardPage',page:page-1})}>Назад</button><span>Страница {page+1}</span><button disabled={pending||state.leaderboardStatus==='LOADING'||!canNext||isPreview} onClick={()=>void send({type:'setLeaderboardPage',page:page+1})}>Далее</button></div></>:null}
 {currentTab==='history'?(state.history?.items?.length?<table><thead><tr><th>Дата</th><th>Соперник</th><th>Результат</th><th>Технический итог</th><th>Elo до</th><th>Elo после</th><th>Δ Elo</th></tr></thead><tbody>{state.history.items.map(r=><tr key={r.matchId}><td>{date(r.finishedAt??r.startedAt)}</td><td>{r.opponent?.nickname??'—'}</td><td>{resultName(r.result)}</td><td>{r.finishReason??'—'}</td><td>{r.eloBefore??'—'}</td><td>{r.eloAfter??'—'}</td><td>{r.eloDelta??'—'}</td></tr>)}</tbody></table>:empty(state.historyStatus??(state.history?'READY':undefined),'Матчей пока нет')):null}
 </section>}</main>
 <footer className="lobby-footer"><div className="footer-user">{state.skinUrl==='/api/skin'?<div className="footer-head" aria-hidden="true"><img src={state.skinUrl} className="face" alt=""/><img src={state.skinUrl} className="hat" alt=""/></div>:null}<div className="footer-identity"><strong>{profile?.nickname??'LUMINANTS'}</strong><small>{flag(profile?.countryCode)} {profile?.countryCode??'COMPETITIVE'}</small></div></div><button className="footer-find" title="Временно: создаёт новый локальный Superflat-мир (Survival, Normal)" disabled={worldPhase!=='idle'||pending||!lobbyInteractive||(!isPreview&&!nativeReady)} onClick={()=>void startTestWorld()}>{worldPhase==='idle'?'FIND MATCH':worldPhase==='requesting'?'ПОДГОТОВКА…':'ЗАГРУЗКА МИРА…'}</button><div className="footer-shortcuts"><button onClick={()=>go('history')}>MATCH HISTORY</button><span>{state.season?.name??'SEASON —'}</span><small>{isPreview?'PREVIEW':state.backendAvailable?'● CONNECTED':'○ OFFLINE'}</small></div></footer>
 {panel&&isPreview?<div className="dev"><b>DEVELOPER PREVIEW</b><button onClick={()=>setDemo(n=>((n??0)+8)%9)}>‹</button><span>{demo===undefined?'Нейтральное':tiers[demo]}</span><button onClick={()=>setDemo(n=>((n??8)+1)%9)}>›</button><button onClick={()=>setDemo(undefined)}>Сброс</button></div>:null}
 </>}
 </div>
 <ConfirmDialog open={leaveTarget!==null} onOpenChange={open=>{if(!open)setLeaveTarget(null);}} title="Несохранённые изменения" description="Применить настройки или отменить изменения перед выходом?">
  <DialogCancel asChild><Button>Продолжить настройку</Button></DialogCancel>
  <Button disabled={pending} onClick={()=>{if(leaveTarget){settingsController.current?.discard();navigate(leaveTarget);setLeaveTarget(null);}}}>Отменить изменения</Button>
  <Button variant="default" disabled={pending} onClick={async()=>{const needsConfirmation=settingsController.current?.changesFullscreen();const ok=await settingsController.current?.apply();if(ok&&!needsConfirmation&&leaveTarget)navigate(leaveTarget);if(ok)setLeaveTarget(null);}}>Применить</Button>
 </ConfirmDialog>
 <LoadingOverlay active={loadingActive} fullscreen title={loadingTitle} description={loadingDescription} playing={!reduced} timeMs={undefined} style={undefined}
  onEnterComplete={()=>dispatchStartup({type:'loading-enter-complete'})} onExitComplete={()=>dispatchStartup({type:'loading-exit-complete'})}/>
 {worldPhase!=='idle'?<div className="world-loading" role="status" aria-live="polite"><div><span className="world-loading-spinner" aria-hidden="true"/><h2>{worldPhase==='requesting'?'ПОДГОТОВКА МИРА':'СОЗДАНИЕ ЛОКАЛЬНОГО МИРА'}</h2><p>Суперплоский мир · Выживание · Нормальная сложность</p><small>Временный тест игрового процесса Luminants</small></div></div>:null}
 {(authBlocked||initialIpcFailed||(startup.stage==='error'&&!startup.hasShownLobby))?<div className="overlay" role="alertdialog" aria-modal="true" aria-labelledby="auth-error-title"><div><img src={logo} alt="Luminants" className="auth-brand"/><h2 id="auth-error-title">{initialIpcFailed?'Нативный интерфейс недоступен':authBlocked?'Ошибка авторизации':'Нет соединения с платформой'}</h2><p role="alert">{initialIpcFailed?nativeError:authMessage}</p><button disabled={pending} onClick={()=>initialIpcFailed?window.location.reload():void send({type:'retry'})}>Повторить</button><button disabled={pending} onClick={()=>void send({type:'openLauncher'})}>Открыть Launcher</button><button disabled={pending} onClick={()=>void send({type:'exit'})}>Выйти</button></div></div>:null}
 </div>
}
// Browser preview instrumentation only; the shipped MCEF build has no Profiler.
const previewCounters=window as Window&{__luminantsReactCommits?:number};
createRoot(document.getElementById('root')!).render(isPreview?
 <React.Profiler id="luminants-lobby" onRender={()=>{previewCounters.__luminantsReactCommits=(previewCounters.__luminantsReactCommits??0)+1;}}><App/></React.Profiler>:
 <App/>);
