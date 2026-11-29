import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { geometry } from '../src/geometry.js';
import { endState, letterState, loaderState, END_DURATION, REVEAL_DURATION, LOOP_DURATION } from '../src/motion.js';

test('all original vector paths are preserved exactly once', () => {
  const original = readFileSync(new URL('../../assets/Luminants_logo.svg', import.meta.url), 'utf8');
  const contours = [...original.matchAll(/<path fill="([^"]+)" d="([^"]+)"/g)]
    .flatMap(([,fill,d]) => d.match(/M[^M]+/g).map(d => fill + d.trim())).sort();
  const result = [...geometry.mark,...geometry.letters.flatMap(l=>l.pieces)].map(({fill,d}) => fill+d).sort();
  assert.deepEqual(result, contours);
  assert.equal(geometry.letters.map(l=>l.name).join(''), 'LUMINANTS');
});

test('logo is fully assembled at reveal end and stays put', () => {
  for (const t of [REVEAL_DURATION, END_DURATION]) {
    const s = endState(t);
    assert.equal(s.shift,0);
    assert.equal(s.scale,1);
    assert.equal(s.split,0);
    assert.equal(s.markOpacity,1);
    assert.equal(s.divider,1);
    for (const field of ['gate','frame','rail','scan','lock']) assert.equal(s[field],0,field);
    assert.equal(s.reveal,1);
    geometry.letters.forEach((l,i)=>l.pieces.forEach((_,j)=>{
      const p=letterState(t,i,j);
      assert.equal(Math.abs(p.x)+Math.abs(p.y)+Math.abs(p.rotation),0);
      assert.equal(p.scale,1);
      assert.equal(p.opacity,1);
    }));
  }
});

test('end screen uses a single signal, then a directed wordmark reveal', () => {
  assert.equal(endState(0).markOpacity, 0);
  assert.ok(endState(170).gate > .8);
  assert.ok(endState(360).frame > .8);
  assert.ok(endState(600).shift < endState(400).shift);
  assert.ok(endState(760).scan > .8);
  assert.ok(letterState(760,0,0).opacity > letterState(760,8,0).opacity);
  assert.ok(endState(1050).lock > .8);
});

test('loader repeats and joins with no visible jump', () => {
  assert.deepEqual(loaderState(0),loaderState(LOOP_DURATION));
  for (const t of [42,620,1950,2170,2500,2760,3190]) assert.deepEqual(loaderState(t),loaderState(t+LOOP_DURATION));
  const left = loaderState(LOOP_DURATION-.001), right=loaderState(0);
  assert.ok(Math.abs(left.scale-right.scale)<.001);
  for (const field of ['markOpacity','frame','seed','bars','traces','guide','signal']) {
    assert.ok(Math.abs(left[field]-right[field])<.001, field);
  }
  assert.equal(loaderState(0).markOpacity, 1);
  assert.equal(loaderState(2200).markOpacity, 0);
  assert.ok(loaderState(2500).bars > .9);
  assert.ok(loaderState(2760).traces > .9);
  assert.equal(loaderState(3000).markOpacity, 1);
  assert.equal(loaderState(3000).scale, 1);
});
