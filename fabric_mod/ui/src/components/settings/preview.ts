import {NativeBridgeError,type NativeOptionField,type RawState,type SettingValue} from '../../bridge';
const fields:Record<string,NativeOptionField>={};
function field(key:string,section:NativeOptionField['section'],label:string,value:SettingValue,options:Partial<NativeOptionField>={}){fields[key]={section,label,value,defaultValue:value,kind:typeof value==='boolean'?'boolean':typeof value==='number'?'number':'select',available:true,restartRequired:false,...options};}
function numeric(key:string,section:NativeOptionField['section'],label:string,value:number,min:number,max:number,step:number){field(key,section,label,value,{kind:step===1?'integer':'number',min,max,step});}
field('fullscreen','display','Полноэкранный режим',false);
field('vsync','display','Вертикальная синхронизация',true);
numeric('gameFps','display','Лимит FPS в игре',120,10,260,10);
numeric('guiScale','display','Масштаб интерфейса Minecraft',0,0,6,1);
numeric('fov','display','Поле зрения (FOV)',70,30,110,1);
numeric('renderDistance','graphics','Дальность прорисовки, чанки',12,2,32,1);
numeric('simulationDistance','graphics','Дальность симуляции, чанки',12,5,32,1);
field('graphicsPreset','graphics','Качество графики','FANCY',{choices:['FAST','FANCY','FABULOUS','CUSTOM']});
numeric('entityDistance','graphics','Дальность сущностей',1,.5,5,.25);
field('particles','graphics','Частицы','ALL',{choices:['ALL','DECREASED','MINIMAL']});
field('clouds','graphics','Облака','FANCY',{choices:['OFF','FAST','FANCY']});
numeric('mipmap','graphics','Уровень Mipmap',4,0,4,1);
numeric('brightness','graphics','Яркость',.5,0,1,.05);
field('cameraBob','graphics','Покачивание камеры',true);
field('entityShadows','graphics','Тени сущностей',true);
numeric('mouseSensitivity','controls','Чувствительность мыши',.5,0,1,.01);
field('invertMouse','controls','Инверсия мыши по вертикали',false);
field('autoJump','controls','Автоматический прыжок',false);
for(const [key,label] of Object.entries({Master:'Общая громкость',Players:'Звуки игроков',Hostile:'Враждебные сущности',Neutral:'Дружественные сущности',Blocks:'Блоки',Ambient:'Окружение',Weather:'Погода',Records:'Музыкальные блоки',Voice:'Голосовой чат',Ui:'Звуки интерфейса Minecraft'}))numeric('volume'+key,'sound',label,1,0,1,.05);
export function mockSettings(state:RawState):RawState{return {...state,nativeOptions:{fields},settings:{reducedMotion:false,musicEnabled:true,musicVolume:.55,effectsQuality:'MEDIUM',lobbyFrameRate:60,videoEnabled:true,skinAnimationEnabled:true},skinUrl:'/test/fixtures/skin.png',skinModel:'classic',version:1,settingsRevision:0};}
export function applyMockSettings(state:RawState,native:Record<string,SettingValue>,lobby:Record<string,SettingValue>,expectedRevision?:number):RawState{
 if(state.fullscreenConfirmation)throw new NativeBridgeError('FULLSCREEN_CONFIRMATION_PENDING','Подтвердите режим экрана.');
 if(expectedRevision!==undefined&&expectedRevision!==state.settingsRevision)throw new NativeBridgeError('STALE_SETTINGS','Настройки обновились.');
 const previous=state.nativeOptions?.fields.fullscreen?.value===true;
 const target=native.fullscreen;
 const revision=(state.settingsRevision??0)+1;
 return {...state,settingsRevision:revision,version:(state.version??0)+1,nativeOptions:{fields:Object.fromEntries(Object.entries(state.nativeOptions?.fields??{}).map(([key,field])=>[key,{...field,value:native[key]??field.value}]))},settings:{...state.settings,...lobby},fullscreenConfirmation:typeof target==='boolean'&&target!==previous?{id:revision,previous,target,timeoutMs:12000}:null};
}
export function resolveMockFullscreen(state:RawState,id:number,confirm:boolean):RawState{
 const guard=state.fullscreenConfirmation;
 if(!guard||guard.id!==id)return state;
 const next={...state,fullscreenConfirmation:null,version:(state.version??0)+1};
 if(confirm)return next;
 return {...applyMockSettings(next,{fullscreen:guard.previous},{}),fullscreenConfirmation:null};
}
