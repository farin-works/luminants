export const END_DURATION = 3200;
export const REVEAL_DURATION = 1380;
export const LOOP_DURATION = 3400;
export const clamp = (v, min = 0, max = 1) => Math.max(min, Math.min(max, v));
export const phase = (t, a, b) => clamp((t - a) / (b - a));
export const out = p => 1 - (1 - p) ** 4;
export const inOut = p => p < .5 ? 8 * p ** 4 : 1 - (-2 * p + 2) ** 4 / 2;
export const mix = (a, b, p) => a + (b - a) * p;
export const envelope = (t, a, b, c, d) => phase(t, a, b) * (1 - phase(t, c, d));
export const modulo = (n, d) => ((n % d) + d) % d;
export const around = (cx, cy, x, y, scale = 1, rotate = 0, sx = 1) =>
  `translate(${cx + x} ${cy + y}) rotate(${rotate}) scale(${scale * sx} ${scale}) translate(${-cx} ${-cy})`;

export function endState(time) {
  const t = clamp(time, 0, END_DURATION);
  const dock = inOut(phase(t, 325, 680));
  const mark = out(phase(t, 150, 365));
  const snap = envelope(t, 220, 290, 325, 440);
  return {
    t,
    shift: 708 * (1 - dock),
    scale: mix(.72, 1, mark) + .035 * snap,
    split: 1 - out(phase(t, 100, 340)),
    markOpacity: phase(t, 135, 230),
    divider: out(phase(t, 610, 840)),
    gate: envelope(t, 15, 110, 225, 460),
    gateProgress: out(phase(t, 15, 335)),
    frame: envelope(t, 185, 265, 420, 710),
    rail: envelope(t, 330, 475, 1000, 1320),
    railProgress: out(phase(t, 340, 920)),
    reveal: phase(t, 465, 1080),
    scan: envelope(t, 465, 535, 995, 1170),
    lock: envelope(t, 960, 1020, 1080, 1380),
  };
}

export function letterState(time, index, piece) {
  const start = 480 + index * 48 + (piece % 2) * 17;
  const p = out(phase(time, start, start + 225));
  const side = (index + piece) % 2 ? -1 : 1;
  return { x: (1-p) * 44, y: side * (1-p) * 32, rotation: 0, scale: 1,
    opacity: phase(time, start, start + 75) };
}

export function loaderState(time) {
  const t = modulo(time, LOOP_DURATION);
  const collapse = inOut(phase(t, 1820, 2050));
  const assemble = out(phase(t, 2610, 2820));
  const sweep = phase(t, 2370, 2860);
  return {
    t,
    scale: t < 2370 ? mix(1, .055, collapse) : mix(.055, 1, assemble),
    markOpacity: (1 - phase(t, 2010, 2070)) + phase(t, 2590, 2680),
    frame: envelope(t, 1530, 1740, 1980, 2210),
    frameSplit: out(phase(t, 1900, 2180)),
    seed: envelope(t, 2020, 2050, 2340, 2420),
    sweep,
    bars: envelope(t, 2370, 2480, 2560, 2700),
    traces: envelope(t, 2530, 2630, 2810, 3030),
    guide: envelope(t, 2750, 2830, 3020, 3400),
    guideX: mix(-210, 210, out(phase(t, 2760, 3160))),
    signal: .5 + .5 * Math.sin(2 * Math.PI * t / LOOP_DURATION),
  };
}
