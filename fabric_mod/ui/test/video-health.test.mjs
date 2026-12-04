import test from 'node:test';
import assert from 'node:assert/strict';
import {VideoHealth} from '../src/video-health.ts';

test('intentional pause never fails a video, including one not decoded yet',()=>{
 const video=new VideoHealth();
 video.resume(0);
 video.pause();
 assert.equal(video.check(1_000_000),undefined);
 video.resume(1_000_000);
 assert.equal(video.check(1_012_001),'first decoded frame timed out');
});

test('resume resets watchdog and prevents paused time from accumulating',()=>{
 const video=new VideoHealth();
 video.resume(0);
 video.decoded(100);
 video.progress(1000);
 video.pause();
 assert.equal(video.check(40000),undefined);
 video.resume(40000);
 assert.equal(video.check(45000),undefined);
 video.progress(45000);
 assert.equal(video.check(50000),undefined);
 assert.equal(video.check(51501),'playback stopped advancing');
});

test('failure and disposal are terminal and ignore stale work',()=>{
 const video=new VideoHealth();
 video.resume(0);
 video.fail();
 video.resume(100);
 assert.equal(video.phase,'failed');
 assert.equal(video.check(90000),undefined);
 video.dispose();
 video.resume(100000);
 assert.equal(video.phase,'disposed');
});
