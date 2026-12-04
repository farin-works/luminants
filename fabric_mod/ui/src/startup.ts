import type {RawState} from './bridge';

/** The browser can only show a lobby after Java has verified its session and profile. */
export function hasVerifiedLobby(state:RawState):boolean {
 const profile=state.profile??state.account;
 return state.phase==='ready' && state.connection?.toUpperCase()==='CONNECTED'
  && state.authenticated===true && state.backendAvailable===true
  && state.profileStatus==='READY' && typeof profile?.nickname==='string'
  && profile.nickname.trim().length>0;
}

export type ConnectionStatus='waiting'|'ready'|'reconnecting'|'error';
export type StartupStage='await-video'|'revealing'|'loading'|'leaving-loading'|'cinematic'|'ready'|'reconnecting'|'error';
export interface StartupState {
 stage:StartupStage;
 connection:ConnectionStatus;
 videoReady:boolean;
 revealed:boolean;
 loaderEntered:boolean;
 minimumAuthorizationElapsed:boolean;
 cinematicStarted:boolean;
 hasShownLobby:boolean;
}

export type StartupEvent=
 | {type:'connection';status:ConnectionStatus}
 | {type:'video-ready'}
 | {type:'reveal-complete'}
 | {type:'loading-enter-complete'}
 | {type:'authorization-minimum-elapsed'}
 | {type:'loading-exit-complete'}
 | {type:'cinematic-complete'};

export function initialStartup(preview=false):StartupState {
 return {stage:preview?'ready':'await-video',connection:preview?'ready':'waiting',videoReady:preview,
  revealed:preview,loaderEntered:false,minimumAuthorizationElapsed:preview,cinematicStarted:preview,hasShownLobby:preview};
}

export function connectionStatus(state:RawState,fetchError:boolean,previouslyShown:boolean):ConnectionStatus {
 if(fetchError || state.phase==='error')return 'error';
 if(hasVerifiedLobby(state))return 'ready';
 if(state.phase==='reconnecting'||state.connection?.toUpperCase()==='RECONNECTING'||previouslyShown)return 'reconnecting';
 return 'waiting';
}

export function transitionStartup(state:StartupState,event:StartupEvent):StartupState {
 switch(event.type){
  case 'connection': {
   const connection=event.status;
   if(connection===state.connection)return state;
   // Finish the initial background reveal even when the network fails first.
   if(state.stage==='await-video'||state.stage==='revealing')return {...state,connection};
   if(connection==='error')return {...state,connection,stage:'error',loaderEntered:false,minimumAuthorizationElapsed:state.hasShownLobby,cinematicStarted:state.hasShownLobby&&state.cinematicStarted};
   if(connection==='reconnecting'){
    if(!state.hasShownLobby)return {...state,connection,stage:'loading',cinematicStarted:false};
    return {...state,connection,stage:'reconnecting',loaderEntered:state.stage==='loading'||state.stage==='reconnecting'?state.loaderEntered:false};
   }
   if(connection==='waiting') {
    if(state.hasShownLobby)return {...state,connection,stage:'reconnecting',loaderEntered:false};
    return {...state,connection,stage:state.revealed?'loading':state.videoReady?'revealing':'await-video',loaderEntered:false,cinematicStarted:false};
   }
   if(state.hasShownLobby)return {...state,connection,stage:state.stage==='reconnecting'?(state.loaderEntered?'leaving-loading':'reconnecting'):'ready'};
   if(state.stage==='reconnecting' || state.stage==='error'){
    if(state.revealed)return {...state,connection,stage:state.loaderEntered&&state.minimumAuthorizationElapsed?'leaving-loading':'loading'};
    return {...state,connection,stage:state.videoReady?'revealing':'await-video'};
   }
   if(state.stage==='loading'&&state.loaderEntered&&state.minimumAuthorizationElapsed)return {...state,connection,stage:'leaving-loading'};
   return {...state,connection};
  }
  case 'video-ready':
   return {...state,videoReady:true,stage:state.stage==='await-video'?'revealing':state.stage};
  case 'reveal-complete':
   if(state.stage!=='revealing')return state;
   return {...state,revealed:true,stage:state.connection==='error'?'error':state.connection==='reconnecting'?'reconnecting':'loading',loaderEntered:false};
  case 'loading-enter-complete':
   if(state.stage!=='loading'&&state.stage!=='reconnecting')return state;
   return {...state,loaderEntered:true,stage:state.connection==='ready'&&state.minimumAuthorizationElapsed?'leaving-loading':state.stage};
  case 'authorization-minimum-elapsed':
   if(state.hasShownLobby||state.stage!=='loading'||!state.loaderEntered)return state;
   return {...state,minimumAuthorizationElapsed:true,stage:state.connection==='ready'?'leaving-loading':state.stage};
  case 'loading-exit-complete':
   if(state.stage!=='leaving-loading'||state.connection!=='ready')return state;
   if(state.hasShownLobby)return {...state,stage:'ready'};
   return {...state,stage:'cinematic',cinematicStarted:true};
  case 'cinematic-complete':
   if(state.stage!=='cinematic'||state.connection!=='ready')return state;
   return {...state,stage:'ready',hasShownLobby:true};
 }
}
