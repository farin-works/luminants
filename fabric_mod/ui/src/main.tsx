import React,{useEffect,useReducer,useRef,useState} from 'react';
import {createRoot} from 'react-dom/client';
import {Swords,Shield,Target,Heart,FlaskConical,Settings,User,ChartNoAxesColumnIncreasing,History,LogOut,RefreshCw} from 'lucide-react';
import {LoadingOverlay} from '../../../temps/src/LuminantsMotion.jsx';
import logo from '../../../assets/Luminants_logo.svg';
import {MODES,initialState,previewState,isPreview,native,sendNative,subscribeNative,decodeState,applyPreview,normalizeRating,NativeBridgeError,type Action,type Tab,type RawState} from './bridge';
import {SkinPreview} from './skin';
import {LobbyVideoBackground} from './LobbyVideoBackground';
import {SettingsScreen,type SettingsController} from './components/settings/SettingsScreen';
import {connectionStatus,hasVerifiedLobby,initialStartup,transitionStartup} from './startup';
import type {Palette} from './bridge';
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
 const [state,setState]=useState<RawState>(isPreview?previewState:initialState),[tab,setTab]=useState<Tab>('play'),[nativeError,setNativeError]=useState(''),[initialIpcFailed,setInitialIpcFailed]=useState(false),[pending,setPending]=useState(false),[panel,setPanel]=useState(isPreview),[demo,setDemo]=useState<number>(),[country,setCountry]=useState(''),[rotation,setRotation]=useState(0);
 const [startup,dispatchStartup]=useReducer(transitionStartup,isPreview,initialStartup);
 const systemReduced=useSystemReducedMotion();
 const reduced=!!state.settings?.reducedMotion||systemReduced;
 const nativeReady=hasVerifiedLobby(state);
 const connection=connectionStatus(state,false,startup.hasShownLobby);
 const authBlocked=state.phase==='error'&&/AUTH|SESSION|ACCOUNT|ELYBY|IDENTITY/.test((typeof state.error==='object'&&state.error?.code||'').toUpperCase());
 const offlineUi=!isPreview&&!authBlocked&&(state.phase==='error'||startup.hasShownLobby);
 const lobbyInteractive=(startup.stage==='ready'&&(isPreview||nativeReady))||offlineUi;
 const busy=useRef(false);
 const initializedTab=useRef(false);
 const [palette,setPalette]=useState<Palette>();
 const settingsController=useRef<SettingsController|null>(null);
 const [leaveTarget,setLeaveTarget]=useState<Tab|null>(null);
 useEffect(()=>{
  if(isPreview)return;
  const ctl=new AbortController();
  const accept=(next:RawState)=>setState(prev=>(next.version??0)<(prev.version??0)?prev:next);
  const unsubscribe=subscribeNative((changes,version)=>setState(prev=>
   version<(prev.version??0)?prev:decodeState({...prev,...changes,version} as Record<string,unknown>)
  ),perf=>setState(prev=>({...prev,performance:perf,windowActive:perf.windowActive})));
  void native.lobby.getState(ctl.signal).then(next=>{accept(next);setInitialIpcFailed(false);})
   .catch(e=>{if(!ctl.signal.aborted){setInitialIpcFailed(true);setNativeError(e instanceof Error?e.message:'Нативный IPC недоступен');}});
  return()=>{ctl.abort();unsubscribe();};
 },[]);
 // Java events carry state revisions; only recover by snapshot if a patch was
 // missed. Normal UI interactions remain event-driven with no full-state poll.
 useEffect(()=>{
  const announced=state.performance?.stateVersion;
  if(isPreview||announced===undefined||announced<=(state.version??0)||initialIpcFailed)return;
  const ctl=new AbortController();
  void native.lobby.getState(ctl.signal).then(next=>{
   setState(prev=>(next.version??0)>(prev.version??0)?next:prev);
  }).catch(e=>{
   if(!ctl.signal.aborted)setNativeError(e instanceof Error?e.message:'Не удалось обновить состояние Minecraft');
  });
  return()=>ctl.abort();
 },[state.performance?.stateVersion,state.version,initialIpcFailed]);
 useEffect(()=>{
  if(!isPreview&&!initializedTab.current&&state.selectedTab){
   initializedTab.current=true;
   setTab(state.selectedTab);
  }
 },[state.selectedTab]);
 useEffect(()=>{const f=(e:KeyboardEvent)=>{if(e.key==='F9'){e.preventDefault();setPanel(v=>!v);} };window.addEventListener('keydown',f);return()=>window.removeEventListener('keydown',f);},[]);
 useEffect(()=>{if(isPreview)return;dispatchStartup({type:'connection',status:connection});},[connection]);
 useEffect(()=>{
  if(isPreview||startup.hasShownLobby||startup.stage!=='loading'||!startup.loaderEntered||startup.minimumAuthorizationElapsed)return;
  // The initial authorization screen stays visible for at least four full seconds,
  // even if the backend has already verified the player.
  const timer=window.setTimeout(()=>dispatchStartup({type:'authorization-minimum-elapsed'}),4000);
  return()=>window.clearTimeout(timer);
 },[startup.stage,startup.loaderEntered,startup.minimumAuthorizationElapsed,startup.hasShownLobby]);
 async function send(action:Action):Promise<boolean>{
  if(isPreview){setState(s=>applyPreview(s,action));return true;}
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
 const selected=(MODES.find(m=>m.id===state.selectedMode)??MODES[0]);const rating=normalizeRating(state.currentRating?.modeId===selected.id?state.currentRating:state.ratings?.items?.find(r=>r.modeId===selected.id));const profile=state.profile??state.account;const currentTab=tab;
 const page=state.leaderboardPage??Math.floor((state.leaderboard?.offset??0)/30);const rows=state.leaderboard?.items??[];const canNext=state.leaderboard?.total!==undefined?(page+1)*30<state.leaderboard.total:rows.length===30;
 const navigate=(t:Tab)=>{
  setTab(t);
  if(!isPreview)void native.settings.saveTab(t).catch(e=>setNativeError(e instanceof Error?e.message:'Не удалось сохранить вкладку'));
 };
 const go=(t:Tab)=>{
  if(currentTab==='settings'&&t!=='settings'&&settingsController.current?.hasChanges()){setLeaveTarget(t);return;}
  navigate(t);
 };
 useEffect(()=>{const onEscape=(event:KeyboardEvent)=>{if(event.key==='Escape'&&lobbyInteractive&&currentTab!=='play'){event.preventDefault();go('play');}};window.addEventListener('keydown',onEscape);return()=>window.removeEventListener('keydown',onEscape);},[currentTab,lobbyInteractive]);
 const empty=(status:string|undefined,label:string)=> <p className="empty">{status==='LOADING'?'Загрузка…':status==='ERROR'?'Не удалось загрузить данные. Нажмите «Обновить».':status==='READY'||status==='EMPTY'?label:'Данные пока недоступны'}</p>;
 const loadingActive=!offlineUi&&(startup.stage==='loading'||startup.stage==='reconnecting');
 const showContent=offlineUi||(startup.stage==='ready'||(startup.hasShownLobby&&['reconnecting','loading','leaving-loading'].includes(startup.stage)))&&(isPreview||nativeReady||startup.hasShownLobby);
 const authMessage=(typeof state.error==='string'?state.error:state.error?.message)||'Не удалось подтвердить сессию Luminants';
 const [loadingTitle,loadingDescription]=startup.hasShownLobby&&startup.stage==='reconnecting'?['СОЕДИНЕНИЕ ПОТЕРЯНО','ПЕРЕПОДКЛЮЧЕНИЕ К ПЛАТФОРМЕ']:['АВТОРИЗАЦИЯ','ПРОВЕРКА СЕССИИ'];
 return <div className={'app '+(currentTab==='settings'?'settings-bg':'')+(reduced?' reduced':'')+(state.settings?.effectsQuality==='LOW'?' effects-low':'')} data-startup={startup.stage}>
 <div className="lobby-video-layer" aria-hidden="true"><LobbyVideoBackground revealed={startup.stage==='revealing'||startup.revealed} cinematic={startup.cinematicStarted} reducedMotion={reduced||state.settings?.effectsQuality==='LOW'} enabled={state.settings?.videoEnabled!==false} paused={state.windowActive===false} onReady={()=>dispatchStartup({type:'video-ready'})} onRevealComplete={()=>dispatchStartup({type:'reveal-complete'})} onCinematicComplete={()=>dispatchStartup({type:'cinematic-complete'})}/></div>
 <div className={'lobby-surface'+(showContent?' is-visible':'')} inert={!lobbyInteractive} aria-hidden={!lobbyInteractive}>
 <header><img src={logo} alt="Luminants"/><nav aria-label="Разделы">{nav.map(([id,label,Icon])=><button key={id} aria-current={currentTab===id?'page':undefined} className={currentTab===id?'selected':''} onClick={()=>go(id)}><Icon size={17}/>{label}</button>)}</nav><div className="header-actions"><span className="connection">{isPreview?'PREVIEW':state.phase==='ready'&&state.backendAvailable?'Подключено':state.connection??'Подключение'}</span><button aria-label="Выйти" title="Выйти" onClick={()=>void send({type:'exit'})}><LogOut size={20}/></button></div></header>
 {(nativeError&&!initialIpcFailed||!state.backendAvailable&&!isPreview&&offlineUi)?<div className="native-notice" role="status">
  {nativeError&&!initialIpcFailed?'Ошибка нативного интерфейса: '+nativeError:'Платформа временно недоступна. Локальные настройки Minecraft работают автономно.'}
  {nativeError?<button type="button" onClick={()=>setNativeError('')} aria-label="Скрыть уведомление">✕</button>:null}
 </div>:null}
 <main className={currentTab==='settings'?'main-settings':undefined}>{currentTab!=='settings'?<aside className="modes"><h1>Дисциплины</h1>{MODES.map((m,i)=>{const Icon=icons[i];return <button key={m.id} className={selected.id===m.id?'mode selected':'mode'} disabled={pending} onClick={()=>void send({type:'setMode',mode:m.id})}><Icon size={22}/><span>{m.name}</span><small>1v1</small></button>;})}<div className="season">{state.season?.name??'Сезон —'}</div></aside>:null}
 {currentTab==='play'?<><section className="arena"><div className="identity"><strong>{profile?.nickname??'Игрок'}</strong><span>{selected.name}</span></div><SkinPreview url={state.skinUrl} skinModel={state.skinModel?.toLowerCase()} rotation={rotation} onRotate={delta=>setRotation(value=>(value+delta+360)%360)} onReset={()=>setRotation(0)} onPalette={setPalette} animated={state.settings?.skinAnimationEnabled!==false} frameRate={state.settings?.lobbyFrameRate??60} windowActive={state.windowActive!==false}/></section><aside className="summary"><span className="eyebrow">Рейтинг режима</span><h2>{rating?(!rating.calibrated?'Калибровка':names[rating.tier]??rating.tier):'Нет данных'}</h2><div className="elo">{rating?.elo??'—'} <small>Elo</small></div>{rating&&!rating.calibrated?<><p>Калибровка: {rating.gamesPlayed} / 10</p><progress max={10} value={rating.gamesPlayed}/></>:null}<dl><dt>Матчи</dt><dd>{rating?.gamesPlayed??'—'}</dd><dt>Победы</dt><dd>{rating?.wins??'—'}</dd><dt>Поражения</dt><dd>{rating?.losses??'—'}</dd><dt>Винрейт</dt><dd>{winrate(rating?.wins,rating?.losses)}</dd></dl><div className="recent"><span>Последние матчи</span><div>{state.history?.items?.slice(0,5).map(r=><span key={r.matchId} title={resultName(r.result)} className={'result '+(r.result??'').toLowerCase()}>{resultName(r.result)}</span>)??'—'}</div>{state.history?.items?.length===0?'—':null}</div></aside></>:
 <section className={'detail'+(currentTab==='settings'?' settings-view':'')}>{currentTab!=='settings'?<div className="detail-title"><h1>{nav.find(n=>n[0]===currentTab)?.[1]}</h1><button disabled={pending||isPreview} onClick={()=>void send({type:'refresh'})}><RefreshCw size={17}/> Обновить</button></div>:null}
 {currentTab==='profile'?<><div className="profile-overview"><div><h2>{profile?.nickname??'Профиль недоступен'}</h2><p>Страна: {flag(profile?.countryCode)} {profile?.countryCode??'Не указана'}</p><p>Регистрация: {date(profile?.createdAt)}</p><p>ID игрока: {profile?.playerId??'—'}</p></div><div className="profile-avatar"><SkinPreview url={state.skinUrl} skinModel={state.skinModel?.toLowerCase()} rotation={rotation} onRotate={delta=>setRotation(value=>(value+delta+360)%360)} onReset={()=>setRotation(0)} onPalette={setPalette} animated={state.settings?.skinAnimationEnabled!==false} frameRate={state.settings?.lobbyFrameRate??60} windowActive={state.windowActive!==false}/></div></div><form onSubmit={e=>{e.preventDefault();void send({type:'setCountry',countryCode:country.toUpperCase()});}}><label>Код страны <input value={country} onChange={e=>setCountry(e.target.value)} maxLength={2} pattern="[A-Za-z]{2}" placeholder="KG" required/></label><button disabled={pending||isPreview}>Сохранить</button></form><h2>Рейтинги</h2>{state.ratings?.items?.length?<table><thead><tr><th>Дисциплина</th><th>Elo</th><th>Тир</th><th>Винрейт</th></tr></thead><tbody>{state.ratings.items.map(r=><tr key={r.modeId}><td>{MODES.find(m=>m.id===r.modeId)?.name??r.modeId}</td><td>{r.elo}</td><td>{r.tier.calibrating||r.matchesPlayed<10?'Калибровка':names[r.tier.name]??r.tier.name}</td><td>{winrate(r.wins,r.losses)}</td></tr>)}</tbody></table>:empty(state.ratingsStatus??(state.ratings?'READY':undefined),'Рейтингов пока нет')}</>:null}
 {currentTab==='leaderboard'?<>{(state.leaderboard?.items?.length?<table><thead><tr><th>Место</th><th>Игрок</th><th>Elo</th><th>Тир</th><th>Победы</th><th>Винрейт</th></tr></thead><tbody>{state.leaderboard.items.map(r=><tr key={r.rank+':'+r.nickname}><td>{r.position??r.rank}</td><td>{flag(r.countryCode)} {r.nickname}</td><td>{r.elo}</td><td>{r.tier?(r.tier.calibrating|| (r.matchesPlayed!==undefined&&r.matchesPlayed<10)?'Калибровка':names[r.tier.name]??r.tier.name):'—'}</td><td>{r.wins??'—'}</td><td>{winrate(r.wins,r.losses)}</td></tr>)}</tbody></table>:empty(state.leaderboardStatus??(state.leaderboard?'READY':undefined),'В этом режиме пока нет участников рейтинга'))}<div className="pagination"><button disabled={pending||state.leaderboardStatus==='LOADING'||page===0||isPreview} onClick={()=>void send({type:'setLeaderboardPage',page:page-1})}>Назад</button><span>Страница {page+1}</span><button disabled={pending||state.leaderboardStatus==='LOADING'||!canNext||isPreview} onClick={()=>void send({type:'setLeaderboardPage',page:page+1})}>Далее</button></div></>:null}
 {currentTab==='history'?(state.history?.items?.length?<table><thead><tr><th>Дата</th><th>Соперник</th><th>Результат</th><th>Технический итог</th><th>Elo до</th><th>Elo после</th><th>Δ Elo</th></tr></thead><tbody>{state.history.items.map(r=><tr key={r.matchId}><td>{date(r.finishedAt??r.startedAt)}</td><td>{r.opponent?.nickname??'—'}</td><td>{resultName(r.result)}</td><td>{r.finishReason??'—'}</td><td>{r.eloBefore??'—'}</td><td>{r.eloAfter??'—'}</td><td>{r.eloDelta??'—'}</td></tr>)}</tbody></table>:empty(state.historyStatus??(state.history?'READY':undefined),'Матчей пока нет')):null}
 {currentTab==='settings'?<SettingsScreen state={state} pending={pending} preview={isPreview} controller={settingsController} submit={(native,lobby)=>send({type:'applyOptions',native,lobby})} onClose={()=>go('play')}/>:null}
 </section>}</main>
 <footer className="lobby-footer"><div className="footer-user">{state.skinUrl==='/api/skin'?<div className="footer-head" aria-hidden="true"><img src={state.skinUrl} className="face" alt=""/><img src={state.skinUrl} className="hat" alt=""/></div>:null}<div className="footer-identity"><strong>{profile?.nickname??'LUMINANTS'}</strong><small>{flag(profile?.countryCode)} {profile?.countryCode??'COMPETITIVE'}</small></div></div><button className="footer-find" title="Матчмейкинг пока недоступен" disabled>FIND MATCH</button><div className="footer-shortcuts"><button onClick={()=>go('history')}>MATCH HISTORY</button><span>{state.season?.name??'SEASON —'}</span><small>{isPreview?'PREVIEW':state.backendAvailable?'● CONNECTED':'○ OFFLINE'}</small></div></footer>
 {panel&&isPreview?<div className="dev"><b>DEVELOPER PREVIEW</b><button onClick={()=>setDemo(n=>((n??0)+8)%9)}>‹</button><span>{demo===undefined?'Нейтральное':tiers[demo]}</span><button onClick={()=>setDemo(n=>((n??8)+1)%9)}>›</button><button onClick={()=>setDemo(undefined)}>Сброс</button></div>:null}
 </div>
 {leaveTarget?<div className='settings-leave-overlay' role='alertdialog' aria-modal='true' aria-label='Несохранённые изменения настроек'>
  <div className='settings-leave-dialog'><h2>Несохранённые изменения</h2><p>Применить настройки или отменить изменения перед выходом?</p>
   <div className='actions'><button onClick={()=>setLeaveTarget(null)}>Продолжить настройку</button>
    <button onClick={()=>{settingsController.current?.discard();navigate(leaveTarget);setLeaveTarget(null);}}>Отменить изменения</button>
    <button className='settings-apply' onClick={async()=>{const needsConfirmation=settingsController.current?.changesFullscreen();const ok=await settingsController.current?.apply();if(ok&&!needsConfirmation)navigate(leaveTarget);setLeaveTarget(null);}}>Применить</button>
   </div>
  </div>
 </div>:null}
 <LoadingOverlay active={loadingActive} fullscreen title={loadingTitle} description={loadingDescription} playing={!reduced} timeMs={undefined} style={undefined}
  onEnterComplete={()=>dispatchStartup({type:'loading-enter-complete'})} onExitComplete={()=>dispatchStartup({type:'loading-exit-complete'})}/>
 {(authBlocked||initialIpcFailed)?<div className="overlay" role="alertdialog" aria-modal="true" aria-labelledby="auth-error-title"><div><img src={logo} alt="Luminants" className="auth-brand"/><h2 id="auth-error-title">{initialIpcFailed?"Нативный интерфейс недоступен":"Ошибка авторизации"}</h2><p role="alert">{initialIpcFailed?nativeError:authMessage}</p><button disabled={pending} onClick={()=>initialIpcFailed?window.location.reload():void send({type:'retry'})}>Повторить</button><button disabled={pending} onClick={()=>void send({type:'openLauncher'})}>Открыть Launcher</button><button disabled={pending} onClick={()=>void send({type:'exit'})}>Выйти</button></div></div>:null}
 </div>
}
createRoot(document.getElementById('root')!).render(<App/>);
