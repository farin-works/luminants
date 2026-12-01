import React, { useEffect, useId, useRef, useState } from 'react';
import { geometry } from './geometry.js';
import './loading.css';
import { END_DURATION, REVEAL_DURATION, LOOP_DURATION, endState, letterState, loaderState, around, envelope, phase, out } from './motion.js';

const PINK = '#FF0058';
const WHITE = '#F3F5F8';
const GRAY = '#B8BEC8';
const wordPaths = [WHITE, PINK].map(fill => ({ fill, d: geometry.letters.flatMap(l => l.pieces).filter(p => p.fill === fill).map(p => p.d).join(' ') }));

function useMotionTime({ timeMs, playing, period, loop, still }) {
  const [elapsed, setElapsed] = useState(0);
  const clock = useRef(0);
  useEffect(() => {
    if (timeMs != null || !playing) return;
    const media = window.matchMedia('(prefers-reduced-motion: reduce)');
    let id = 0, prev;
    const tick = now => {
      if (prev != null) clock.current += now - prev;
      prev = now;
      const t = loop ? clock.current % period : Math.min(clock.current, period);
      setElapsed(t);
      if (loop || t < period) id = requestAnimationFrame(tick);
    };
    const sync = () => {
      cancelAnimationFrame(id);
      prev = undefined;
      if (media.matches) setElapsed(still);
      else id = requestAnimationFrame(tick);
    };
    sync();
    media.addEventListener('change', sync);
    return () => { cancelAnimationFrame(id); media.removeEventListener('change', sync); };
  }, [timeMs, playing, period, loop, still]);
  return timeMs ?? elapsed;
}

function Mark({ split = 0, scale = 1, rotation = 0, shift = 0, opacity = 1 }) {
  return <g opacity={opacity} transform={around(144, 128, shift, 0, scale, rotation)}>
    {geometry.mark.map(({ d, fill }, i) => {
      const pink = fill === PINK;
      return <path key={i} d={d} fill={fill}
        transform={around(144, 128, split * (pink ? -84 : 96), split * (pink ? -75 : 69), 1, split * (pink ? -12 : 12))} />;
    })}
  </g>;
}

function Divider({ progress }) {
  const y = 140, len = 94 * progress;
  return <g opacity={progress} stroke={GRAY} fill="none">
    <path d={`M344 ${y - 6} V${y - 6 - len * 88 / 94} M344 ${y + 6} V${y + 6 + len * 88 / 94}`} strokeWidth="2"/>
    {[40,140,240].map(yy => <path key={yy} d={`M${344 - 12 * progress} ${yy} H${344 + 12 * progress}`} strokeWidth="4"/>)}
  </g>;
}

// A single cinematic signal: converging blades, docking mark, and a wordmark scan.
function TrailerGate({ s }) {
  const distance = 1500 * (1 - s.gateProgress);
  const blade = 'M-540 -31 H-38 L0 0 -38 31 H-540 L-571 0Z';
  const travel = 1 - out(phase(s.t, 225, 455));
  return <g transform="translate(852 128)" aria-hidden="true">
    <g transform="rotate(-32)" opacity={s.gate}>
      {[-1,1].map(dir => <g key={dir} transform={`scale(${dir} 1) translate(${-distance} 0)`}>
        <path d={blade} fill="#101014" opacity=".8" transform="translate(10 16)"/>
        <path d={blade} fill={dir === -1 ? WHITE : PINK} transform={`scale(1 ${.28+.72*travel})`}/>
        <path d="M-900 -54H-20 M-650 53H-90" stroke={WHITE} strokeWidth="3" fill="none" opacity=".75"/>
        <path d="M-220 -68 h90 M-150 68 h54" stroke={PINK} strokeWidth="5" fill="none"/>
      </g>)}
    </g>
    <g opacity={s.frame} stroke={WHITE} fill="none" transform={`translate(${s.shift-708} 0) scale(${1 + .2 * phase(s.t, 400, 680)})`}>
      <path d="M-174 -112 V-174 H-112 M112 -174H174V-112 M174 112V174H112 M-112 174H-174V112" strokeWidth="3"/>
      <path d="M-184 -72 V-184 H-72 M184 72V184H72" stroke={PINK} strokeWidth="5"/>
      {[-1,1].map(dir=><g key={dir} transform={`scale(${dir} 1)`}>
        {Array.from({length:7},(_,i)=><path key={i} d={`M${192+i*12} ${-5-(i%3)*3} v${10+(i%3)*6}`} strokeWidth={i===0?4:2} opacity={1-i*.08}/>)}
        <path d="M276 0H460" strokeWidth="2" opacity=".5"/>
      </g>)}
    </g>
  </g>;
}

function TrailerRails({ s }) {
  const x = 852;
  const extent = 1090 * s.railProgress;
  return <g opacity={s.rail} fill="none" stroke={WHITE} aria-hidden="true">
    <path d={`M${x-extent} -20 H${x+extent} M${x-extent} 284 H${x+extent}`} strokeWidth="2" opacity=".45"/>
    <path d={`M${x-extent} -20 h52 M${x+extent} 284 h-52`} stroke={PINK} strokeWidth="5"/>
    {[-1,1].map(dir=><g key={dir} transform={`translate(${x+dir*extent} 128) scale(${dir} 1)`}>
      <path d="M0 -148 V156 M-14 -148H18 M-14 156H18" strokeWidth="2.4" opacity=".72"/>
      {Array.from({length:9},(_,i)=><path key={i} d={`M${-i*14-12} -148 v${i%4===0?-19:-9}`} strokeWidth="2.4" opacity={.8-i*.05}/>)}
      <path d="M-12 156h34l-34 34Z" stroke="none" fill={dir===1 ? PINK : WHITE}/>
    </g>)}
    <g opacity=".8">
      {[0,1,2].map(i=><React.Fragment key={i}>
        <SignalGlyph x={x-extent+80+i*28} y={-54} t={s.t} index={i}/>
        <SignalGlyph x={x+extent-80-i*28} y={318} t={s.t} index={i+3}/>
      </React.Fragment>)}
    </g>
  </g>;
}

function TrailerScan({ s }) {
  const x = 380 + 1490*s.reveal;
  return <g opacity={s.scan} aria-hidden="true">
    <g transform={`translate(${x} 132)`}>
      <path d="M106 -190 L-106 190" stroke={PINK} strokeWidth="6"/>
      <path d="M123 -190 L-89 190 M80 -190 L-132 190" stroke={WHITE} strokeWidth="2" opacity=".7"/>
      <path d="M106 -190 h95 M-106 190 h-95" stroke={WHITE} strokeWidth="3" opacity=".8"/>
      <path d="M106 -190 l22 0 -22 22Z M-106 190 l-22 0 22 -22Z" fill={WHITE}/>
      {Array.from({length:6},(_,i)=><path key={i} d={`M${130+i*13} -176 v${i%2?7:13}`} stroke={WHITE} strokeWidth="2" opacity=".7"/>)}
    </g>
  </g>;
}

/** Trailer end screen. One 1.38s reveal, then a clean logo hold. */
export function LuminantsEndScreen({ timeMs, playing = true, background = '#101014', className, style }) {
  const time = useMotionTime({ timeMs, playing, period: REVEAL_DURATION, loop: false, still: REVEAL_DURATION });
  const s = endState(time);
  const clip = useId();
  const edge = 380 + 1490*s.reveal;
  const complete = s.t >= REVEAL_DURATION;
  return <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1920 1080" role="img" aria-label="LUMINANTS"
    className={className} style={{ display:'block', width:'100%', height:'auto', ...style }}>
    <rect width="1920" height="1080" fill={background}/>
    <defs><clipPath id={clip} clipPathUnits="userSpaceOnUse">
      <path d={`M0 -240 H${edge+208} L${edge-208} 504 H0Z`}/>
    </clipPath></defs>
    <g transform="translate(193.2 424.8) scale(0.9)">
      <TrailerGate s={s}/>
      <TrailerRails s={s}/>
      <g opacity={s.lock} fill="none" stroke={WHITE} strokeWidth="2.5" aria-hidden="true">
        <path d="M-30 42 V-30 H42 M-30 212V286H42 M1662 -30H1734V42 M1662 286H1734V212"/>
        <path d="M-30 -30h38 M1734 286h-38" stroke={PINK} strokeWidth="6"/>
        <path d="M390 56H1718 M390 208H1718" opacity=".35"/>
      </g>
      <Mark split={s.split*.42} scale={s.scale} shift={s.shift} opacity={s.markOpacity}/>
      <Divider progress={s.divider}/>
      {complete ? wordPaths.map(({d,fill})=><path key={fill} d={d} fill={fill}/>) :
        <g clipPath={`url(#${clip})`}>
          {geometry.letters.map((letter,i)=><g key={i}>
            {letter.pieces.map(({d,fill},j)=>{
              const p=letterState(s.t,i,j);
              return <path key={j} d={d} fill={fill} opacity={p.opacity}
                transform={around(letter.center,132,p.x,p.y,p.scale,p.rotation)}/>;
            })}
          </g>)}
        </g>}
      <TrailerScan s={s}/>
    </g>
  </svg>;
}

// The signal travels along the centre axis; the scale marks move with its ends.
function SignalGlyph({ x, y, t, index, mirror = false }) {
  const turn = Math.floor(t / LOOP_DURATION * 32 + index * .7) % 8;
  const diamond = turn === 2 || turn === 3;
  const square = turn === 4 || turn === 5;
  return <g transform={`translate(${x} ${y}) rotate(${mirror ? 180 : 0})`} stroke={WHITE} strokeWidth="2.6" fill="none">
    {diamond ? <><path d="M0 -12 L12 0 0 12 -12 0Z"/><path d="M-12 0H12 M0 -12V12"/></> :
      square ? <><rect x="-8" y="-8" width="16" height="16"/><rect x="-3" y="-3" width="6" height="6" fill={WHITE}/></> :
        <path d="M-12 0H12 M0 -12V12" transform={`rotate(${turn === 1 || turn === 7 ? 45 : 0})`}/>}
  </g>;
}

function SignalAxis({ s, wide }) {
  const center = 144;
  const reach = wide ? 2600 : 220;
  // An outward packet repeats once per loop. During assembly the signal resumes at the emblem.
  const travel = out(phase(s.t, 100, 1870));
  const resume = out(phase(s.t, 2680, 3000));
  const distance = wide ? (s.t < 2370 ? 180 + 1050 * travel : 180 + 1050 * (1-resume) * phase(s.t, 2680, 2760)) : 155 + 22 * Math.sin(s.t / LOOP_DURATION * Math.PI * 2);
  const span = wide ? 150 : 33;
  const packetOpacity = (1-phase(s.t, 1900, 2170)) + phase(s.t, 2700, 2860);
  return <g opacity={packetOpacity * (wide ? .86 : .66)}>
    {[-1,1].map(dir => <g key={dir} transform={`translate(${center} 128) scale(${dir} 1)`}>
      <path d={`M${distance+span} 0 H${reach}`} stroke={WHITE} strokeWidth={wide ? 2.4 : 2.8}/>
      {Array.from({length: wide ? 13 : 6}, (_,i) => {
        const n = wide ? 13 : 6;
        const wave = .45 + .55 * Math.abs(Math.sin(i * 1.74 - s.t / LOOP_DURATION * Math.PI * 14));
        const taper = 1 - i / n * .65;
        const h = (wide ? 37 : 16) * wave * taper;
        return <path key={i} d={`M${distance + i*span/n} ${-h/2} v${h}`} stroke={i===0 ? PINK : WHITE}
          strokeWidth={i===0 ? (wide?5:3.5) : (wide?3.1:2.5)} opacity={.65+.35*taper}/>;
      })}
    </g>)}
  </g>;
}

/** Shared geometry and choreography for the icon and reconnect overlay. */
function SignalArtwork({ s, wide = false }) {
  const extent = wide ? 2600 : 260;
  const frameOffset = s.frameSplit * 112;
  const sweepExtent = wide ? 3900 : 540;
  const sweepTip = sweepExtent * (1 - 2 * out(phase(s.t, 2370, 2530)));
  const barWidth = (wide ? 92 : 70) - (wide ? 86 : 64) * out(phase(s.t, 2560, 2700));
  const guideShift = out(phase(s.t, 2720, 3040));
  const guideHalf = 164 + guideShift * (wide ? 780 : 75);
  const horizontalShift = 156 + guideShift * 52;
  return <g aria-hidden="true">
    <SignalAxis s={s} wide={wide}/>
    {wide && <g opacity=".84">
      {[0,1,2].map(i => <React.Fragment key={i}>
        <SignalGlyph x={-1370+i*36} y={95} t={s.t} index={i}/>
        <SignalGlyph x={1585+i*36} y={161} t={s.t} index={i+3} mirror/>
      </React.Fragment>)}
    </g>}
    <g opacity={s.frame} stroke={WHITE} fill="none">
      {[-1,1].map((dir,i)=><rect key={dir} x={-22+dir*frameOffset} y={-34-dir*frameOffset} width="332" height="324"
        strokeWidth={i===0?5:3} opacity={1-s.frameSplit*.44}/>)}
      <rect x={-7} y={-17} width="302" height="290" strokeWidth="2" opacity={(1-s.frameSplit)*.65}/>
      <path stroke={PINK} strokeWidth="5" d="M-22 7 V-34 H19 M267 290 H310 V249"/>
    </g>
    <g transform="translate(144 128) rotate(-32)">
      {[-1,1,-1].map((dir,i) => {
        const y = (i-1)*(wide?112:86) - barWidth/2;
        const tip = dir*sweepTip;
        const end = dir*sweepExtent;
        const d = `M${end} ${y} H${tip} L${tip+dir*32} ${y+barWidth} H${end} Z`;
        return <g key={i} opacity={s.bars}>
          <path fill="#101014" opacity=".68" transform={`translate(16 ${wide?42:21})`} d={d}/>
          <path fill={i===1?PINK:WHITE} d={d}/>
          <path fill={WHITE} opacity=".35" d={`M${end} ${y-7} H${tip} V${y-4} H${end}Z`}/>
        </g>;
      })}
      <g opacity={s.traces} stroke={WHITE} strokeWidth="2.8" fill="none">
        {[-1,0,1].map(i=><g key={i} transform={`translate(0 ${i*(wide?112:86)})`}>
          <path d="M-3900 20 H3900" stroke="#101014" opacity=".5"/>
          <path d="M-3900 0 H3900" stroke={i===0?PINK:WHITE}/>
        </g>)}
      </g>
    </g>
    <g opacity={s.guide} stroke={WHITE} fill="none">
      {[-1,1].map(dir=><g key={dir}>
        <path d={`M${144+dir*guideHalf} ${128-extent} V${128+extent}`} strokeWidth={dir===-1?5:2.5}/>
        <path d={`M${144-extent} ${128+dir*horizontalShift} H${144+extent}`} strokeWidth={dir===1?6:2} opacity={1-guideShift*.65}/>
        <path d={`M${144+dir*guideHalf+dir*12} ${128+dir*horizontalShift+dir*12} h${dir*36} l${-dir*36} ${dir*36} Z`} fill={WHITE} stroke="none"/>
      </g>)}
    </g>
    <rect x="134" y="118" width="20" height="20" fill={WHITE} opacity={s.seed} transform={`rotate(${45+90*phase(s.t, 2050, 2370)} 144 128)`}/>
    <Mark scale={s.scale} opacity={s.markOpacity}/>
    <g opacity={s.markOpacity*(1-s.frame)*.66} stroke={WHITE} fill="none" strokeWidth="2.3">
      <path d="M-21 -48 V-17 M-44 -17 H-6 M309 304 V273 M295 273 H332"/>
      <path d="M-6 -17 H83 M213 273 H309" opacity=".4"/>
    </g>
  </g>;
}

/** Icon-only signal animation, sized for an inline loading indicator. */
export function LuminantsLoader({ size = 96, timeMs, playing = true, className, style, label = 'Загрузка' }) {
  const time = useMotionTime({ timeMs, playing, period: LOOP_DURATION, loop: true, still: 0 });
  return <svg xmlns="http://www.w3.org/2000/svg" viewBox="-76 -92 440 440" width={size} height={size}
    role="status" aria-label={label} className={className} style={{ display:'block', overflow:'hidden', ...style }}>
    <SignalArtwork s={loaderState(time)}/>
  </svg>;
}

/** Controlled loading overlay. The caller owns status and retry logic. */
export function LoadingOverlay({ active, fullscreen = true, timeMs, playing = true,
  title, description, className = '', style, onExitComplete, onEnterComplete }) {
  const root = useRef(null);
  const callbacks = useRef({ onExitComplete, onEnterComplete });
  callbacks.current = { onExitComplete, onEnterComplete };
  const [visible, setVisible] = useState(active);
  useEffect(() => {
    if (active) setVisible(true);
    const element = root.current;
    if (!element || (!active && !visible)) return;
    let cancelled = false;
    let completed = false;
    const finish = () => {
      if (cancelled || completed) return;
      completed = true;
      if (!active) setVisible(false);
      (active ? callbacks.current.onEnterComplete : callbacks.current.onExitComplete)?.();
    };
    const transition = event => {
      if (event.target === element && event.propertyName === 'opacity') finish();
    };
    element.addEventListener('transitionend', transition);
    // A missing transition event (hidden page, reduced motion) must not hang.
    const timer = window.setTimeout(finish, !playing || window.matchMedia('(prefers-reduced-motion: reduce)').matches ? 0 : 550);
    return () => { cancelled = true; clearTimeout(timer); element.removeEventListener('transitionend', transition); };
  }, [active, visible, playing]);
  const time = useMotionTime({ timeMs, playing: (active || visible) && playing, period: LOOP_DURATION, loop: true, still: 0 });
  return <div ref={root} className={`luminants-loading ${fullscreen ? 'luminants-loading--fixed' : ''} ${className}`}
    data-active={active} data-visible={active || visible} data-reduced={!playing} aria-hidden={!active && !visible} inert={!active && !visible} style={style}>
    <svg xmlns="http://www.w3.org/2000/svg" viewBox="-1456 -772 3200 1800" preserveAspectRatio="xMidYMid slice"
      aria-hidden="true" className="luminants-loading__motion">
      <SignalArtwork s={loaderState(time)} wide/>
    </svg>
    <div className="luminants-loading__telemetry" role="status" aria-live="polite" aria-atomic="true">
      <span>{title}</span><span>{description}</span>
    </div>
    <div className="luminants-loading__corners" aria-hidden="true"><i/><i/><i/><i/></div>
  </div>;
}

export { END_DURATION, REVEAL_DURATION, LOOP_DURATION };
