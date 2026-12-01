import React, { useEffect, useRef, useState } from 'react';
import { createRoot } from 'react-dom/client';
import { LuminantsEndScreen, LuminantsLoader, LoadingOverlay, END_DURATION, REVEAL_DURATION, LOOP_DURATION } from './LuminantsMotion.jsx';
import './preview.css';

function usePreview(duration, loop) {
  const initial = window.matchMedia('(prefers-reduced-motion: reduce)').matches && !loop ? duration : 0;
  const [time, setTime] = useState(initial);
  const [speed, setSpeed] = useState(1);
  const [playing, setPlaying] = useState(() => !window.matchMedia('(prefers-reduced-motion: reduce)').matches);
  const cursor = useRef(initial);
  useEffect(() => {
    if (!playing) return;
    let id, prev;
    const tick = now => {
      if (prev != null) cursor.current += (now - prev) * speed;
      prev = now;
      if (loop) cursor.current %= duration;
      if (cursor.current >= duration) { cursor.current = duration; setTime(duration); setPlaying(false); return; }
      setTime(cursor.current);
      id = requestAnimationFrame(tick);
    };
    id = requestAnimationFrame(tick);
    return () => cancelAnimationFrame(id);
  }, [playing, duration, loop, speed]);
  const seek = value => { cursor.current = value; setTime(value); };
  return {time, playing, seek, speed, setSpeed,
    toggle: () => { if (cursor.current >= duration) seek(0); setPlaying(v => !v); },
    replay: () => { seek(0); setPlaying(true); },
    pause: () => setPlaying(false)};
}

const seconds = ms => (ms/1000).toFixed(2) + 's';
function Controls({ clock, duration, title }) {
  return <div className="controls">
    <button onClick={clock.replay} aria-label={`Повторить ${title}`}>↻</button>
    <button onClick={clock.toggle} aria-label={`${clock.playing ? 'Приостановить' : 'Запустить'} ${title}`}>{clock.playing ? 'Ⅱ' : '▶'}</button>
    <input aria-label={`Позиция: ${title}`} type="range" min="0" max={duration} step="1" value={clock.time}
      onChange={e => {clock.pause(); clock.seek(+e.target.value);}}/>
    <output>{seconds(clock.time)} / {seconds(duration)}</output>
    <select className="preview-speed" value={clock.speed} onChange={e=>clock.setSpeed(+e.target.value)} aria-label={`Скорость: ${title}`}>
      {[0.25,0.5,1].map(v=><option key={v} value={v}>{v}×</option>)}
    </select>
  </div>;
}
function GameBackdrop() {
  return <div className="match-backdrop" aria-hidden="true">
    <svg viewBox="0 0 960 540" preserveAspectRatio="xMidYMid slice" className="match-world">
      <rect width="960" height="540" fill="#8195a3"/>
      <path d="M0 126H132V112H243V126H386V143H0 M655 86h120V72h185v36H655" fill="#c9d4d6" opacity=".65"/>
      <path d="M0 220L160 184 292 211 465 172 635 213 790 182 960 218V540H0Z" fill="#5a7475"/>
      <path d="M0 296L145 250 250 280 430 224 563 280 728 238 960 281V540H0Z" fill="#526849"/>
      <path d="M0 372L480 251 960 372V540H0Z" fill="#829763"/>
      <path d="M0 450L480 301 960 450V540H0Z" fill="#9b9e87"/>
      <g stroke="#777e6d" strokeWidth="2" opacity=".68">
        {Array.from({length:13},(_,i)=><path key={i} d={`M${-420+i*150} 540 L480 301 L${1380-i*150} 540`} fill="none"/>)}
        {[350,382,420,470,520].map(y=><path key={y} d={`M0 ${y}H960`}/>)}
      </g>
      <g fill="#777c80" stroke="#565e66" strokeWidth="2">
        <path d="M0 122H93V176H174V226H236V333L0 432Z"/>
        <path d="M960 122H867V176H786V226H724V333L960 432Z"/>
        <path d="M0 122L54 92 147 92 93 122Z" fill="#b7b8b2"/>
        <path d="M93 176L147 146H228L174 176Z" fill="#b7b8b2"/>
        <path d="M960 122L906 92H813L867 122Z" fill="#b7b8b2"/>
        <path d="M867 176L813 146H732L786 176Z" fill="#b7b8b2"/>
        <path d="M0 210L93 176V333L0 372Z" fill="#676d72"/>
        <path d="M960 210L867 176V333L960 372Z" fill="#676d72"/>
      </g>
      <g fill="#3d4b43">
        {[100,204,756,860].map((x,i)=><g key={x} transform={`translate(${x} ${i%2?223:192})`}><rect x="-8" y="-30" width="16" height="58" fill="#6b5544"/><path d="M-38 -25V-66H-19V-89H21V-66H39V-25Z" fill="#455e48"/></g>)}
      </g>
      <g transform="translate(720 440) rotate(-42)" stroke="#273f43" strokeWidth="4">
        <path d="M-13 60H13V-16H24V-34H11V-167H-11V-34H-24V-16H-13Z" fill="#597b82"/>
        <path d="M0 -165H11V-34H0Z" fill="#9fd2d8" stroke="none"/>
      </g>
      <path d="M480 261v18m-9-9h18" stroke="#fff" strokeWidth="1.5" opacity=".8"/>
    </svg>
    <div className="match-hud"><span><b>DUEL</b> / TRAINING ARENA</span><span>02 : 18</span><span>0 — 0</span></div>
    <div className="match-hotbar">{['♥','♥','♥','♥','♥','♥','♥','♥','♥','♥'].map((x,i)=><span key={i}>{x}</span>)}<div>{Array.from({length:9},(_,i)=><i key={i} className={i===0?'chosen':''}>{i===0?'▰':i===1?'◆':''}</i>)}</div></div>
    <span className="match-caption">СХЕМАТИЧНОЕ ПРЕВЬЮ ИГРОВОГО ЭКРАНА</span>
  </div>;
}
function App() {
  const end = usePreview(END_DURATION, false);
  const loop = usePreview(LOOP_DURATION, true);
  const reconnect = usePreview(LOOP_DURATION, true);
  const [disconnected,setDisconnected] = useState(true);
  const toggleConnection = () => {
    if (disconnected) reconnect.pause(); else reconnect.replay();
    setDisconnected(v => !v);
  };
  const [size,setSize] = useState(144);
  const [full,setFull] = useState(false);
  useEffect(() => {
    const escape = e => { if (e.key === 'Escape') setFull(false); };
    window.addEventListener('keydown', escape);
    return () => window.removeEventListener('keydown', escape);
  }, []);
  return <main>
    <header><div className="brand"><i/> LUMINANTS <span>/ MOTION LAB</span></div><span className="status">03 / MOTION STUDIES</span></header>
    <div className="heading"><p className="eyebrow">VISUAL IDENTITY — 01</p><h1>Light assembly<span>.</span></h1><p>Три режима движения. Одна идентичность.</p></div>
    <section className="panel">
      <div className="panel-head"><div><span className="eyebrow">01 / TRAILER</span><h2>End screen</h2></div><div className="tag">16:9 · {seconds(REVEAL_DURATION)} REVEAL</div></div>
      <div className={`screen ${full ? 'expanded' : ''}`}>
        <LuminantsEndScreen timeMs={end.time}/>
        <button className="expand" onClick={() => setFull(v=>!v)} aria-label={full?'Закрыть полноэкранный просмотр':'Раскрыть просмотр'}>{full?'×':'⤢'}</button>
      </div>
      <Controls clock={end} duration={END_DURATION} title="эндскрина"/>
    </section>
    <section className="panel">
      <div className="panel-head"><div><span className="eyebrow">02 / INTERFACE</span><h2>Icon loop</h2></div><div className="tag">{seconds(LOOP_DURATION)} · SEAMLESS</div></div>
      <div className="loader-stage"><LuminantsLoader timeMs={loop.time} size={size}/><div className="sizes">
        {[32,64,96,144,224].map(v=><button key={v} className={v===size?'selected':''} onClick={()=>setSize(v)}>{v}px</button>)}
      </div></div>
      <Controls clock={loop} duration={LOOP_DURATION} title="лоадера"/>
    </section>
    <section className="panel">
      <div className="panel-head"><div><span className="eyebrow">03 / NETWORK</span><h2>Reconnect overlay</h2></div><div className="tag">LIVE STATE · {seconds(LOOP_DURATION)} LOOP</div></div>
      <div className="match-stage">
        <GameBackdrop/>
        <LoadingOverlay active={disconnected} fullscreen={false} timeMs={reconnect.time} title="СОЕДИНЕНИЕ ПОТЕРЯНО" description="ВОССТАНОВЛЕНИЕ СОЕДИНЕНИЯ"/>
      </div>
      <div className="connection-controls"><span className="connection-state" data-disconnected={disconnected}><i/>{disconnected?'Соединение потеряно':'Соединение установлено'}</span><button onClick={toggleConnection}>{disconnected?'Восстановить соединение':'Разорвать соединение'}</button></div>
      <Controls clock={reconnect} duration={LOOP_DURATION} title="реконнекта"/>
    </section>
    <footer>ORIGINAL SVG GEOMETRY <span>·</span> FLAT COLOR <span>·</span> REACT / SVG</footer>
  </main>;
}
createRoot(document.getElementById('root')).render(<App/>);
