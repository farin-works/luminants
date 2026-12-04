import test from 'node:test';
import assert from 'node:assert/strict';
import {FrameScheduler} from '../src/frame-scheduler.ts';

function run(displayHz, targetHz, seconds=10) {
  const scheduler=new FrameScheduler();
  const emitted=[];
  for(let frame=0;frame<=Math.floor(displayHz*seconds);frame++){
    const now=frame*1000/displayHz;
    const result=scheduler.step(now,targetHz);
    if(result.render)emitted.push({now,delta:result.delta});
  }
  return emitted;
}

test('60 and 59.94 Hz are not accidentally cut in half',()=>{
  for(const refreshRate of [60,59.94]){
    const frames=run(refreshRate,60);
    assert.ok(frames.length>=refreshRate*9.8, `${refreshRate} Hz: ${frames.length} frames`);
    assert.ok(frames.every(frame=>frame.delta<=0.1));
  }
});

test('capped animation tracks 120, 144, 165, 240 Hz displays without accumulated drift',()=>{
  for(const refresh of [120,144,165,240]){
    for(const target of [30,60,120,144]){
      const frames=run(refresh,target);
      const expected=Math.min(refresh,target)*10;
      assert.ok(Math.abs(frames.length-expected)<Math.max(4, expected*.005), `${refresh}->${target}: ${frames.length}, expected ${expected}`);
    }
  }
});

test('irregular RAF intervals, long pauses and FPS changes never cause catch-up bursts',()=>{
  const clock=new FrameScheduler();
  const times=[0,10,17,32,48,49,65,120,122,124,157,5000,5016.67,5033.34];
  for(const time of times){
    const result=clock.step(time,60);
    assert.equal(typeof result.render,'boolean');
    assert.ok(result.delta>=0&&result.delta<=0.1);
  }
  assert.equal(clock.step(6000,60).delta,0);
  assert.equal(clock.step(6010,120).delta,0);
  assert.equal(clock.step(6018.4,120).render,true);
  clock.reset();
  assert.deepEqual(clock.step(0,60),{render:true,delta:0});
});

test('old now-last gate systematically dropped every other 60 Hz frame',()=>{
  let last=0,old=0;
  for(let i=1;i<=600;i++){
    const now=i*1000/60;
    if(now-last<1000/60)continue;
    last=now;old++;
  }
  const modern=run(60,60).length;
  assert.ok(old<modern-100,`old ${old}, new ${modern}`);
});
