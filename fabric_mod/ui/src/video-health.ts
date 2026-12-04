export type PlaybackPhase='initializing'|'playing'|'paused'|'disabled'|'failed'|'disposed';

/** Tracks only periods when the video is expected to advance. The player owns
 * the actual timers, so pause and disposal can clear them entirely. */
export class VideoHealth {
  phase:PlaybackPhase='disabled';
  private ready=false;
  private since=0;

  resume(now:number):void{
    if(this.phase==='failed'||this.phase==='disposed')return;
    this.since=now;
    this.phase=this.ready?'playing':'initializing';
  }
  pause():void{
    if(this.phase!=='disposed'&&this.phase!=='failed')this.phase='paused';
  }
  decoded(now:number):void{
    this.ready=true;
    if(this.phase==='initializing')this.phase='playing';
    this.since=now;
  }
  progress(now:number):void{
    if(this.phase==='playing')this.since=now;
  }
  check(now:number):'first decoded frame timed out'|'playback stopped advancing'|undefined {
    if(this.phase==='initializing'&&now-this.since>12000)return 'first decoded frame timed out';
    if(this.phase==='playing'&&now-this.since>6500)return 'playback stopped advancing';
  }
  fail():void{if(this.phase!=='disposed')this.phase='failed';}
  dispose():void{this.phase='disposed';}
}
