import {test,expect} from '@playwright/test';
import {writeFile} from 'node:fs/promises';
import {fileURLToPath} from 'node:url';

const out=fileURLToPath(new URL('../../evidence/browser-performance.json',import.meta.url));

type Sample={
  p50RafMs:number;p95RafMs:number;p99RafMs:number;
  longTasks:number;longTaskDurationMs:number;
  videoDroppedFrames:number|null;videoTotalFrames:number|null;
  webglContextCreates:number;canvasCount:number;
  reactCommits:number|null;webglDrawCalls:number|null;
  peakPendingRaf:number|null;pendingRafAtEnd:number|null;
  jsHeapUsedBytes:number|null;taskDurationSeconds:number|null;
};

async function measure(page:import('@playwright/test').Page):Promise<Sample>{
  const session=await page.context().newCDPSession(page);
  await session.send('Performance.enable');
  const begin=Object.fromEntries((await session.send('Performance.getMetrics')).metrics.map(({name,value})=>[name,value]));
  const sample=await page.evaluate(async()=>{
    const raf:number[]=[];
    const longTasks:number[]=[];
    const counters=(window as unknown as {__luminantsPerf?:{pending:number;peak:number;draws:number};__luminantsReactCommits?:number});
    const perf=counters.__luminantsPerf;
    const startingDraws=perf?.draws??0;
    const startingCommits=counters.__luminantsReactCommits;
    if(perf)perf.peak=perf.pending;
    const initialQuality=document.querySelector('video')?.getVideoPlaybackQuality?.();
    const initialDropped=initialQuality?.droppedVideoFrames??0;
    const initialFrames=initialQuality?.totalVideoFrames??0;
    const observer=new PerformanceObserver(list=>{
      for(const entry of list.getEntries())longTasks.push(entry.duration);
    });
    try{observer.observe({entryTypes:['longtask']});}catch{/* unsupported browser */}
    await new Promise<void>(resolve=>{
      const start=performance.now();
      let last:number|undefined;
      function tick(time:number){
        if(last!==undefined)raf.push(time-last);
        last=time;
        if(time-start>=2400)resolve();
        else requestAnimationFrame(tick);
      }
      requestAnimationFrame(tick);
    });
    observer.disconnect();
    const sorted=raf.sort((a,b)=>a-b);
    const percentile=(fraction:number)=>Number((sorted[Math.floor((sorted.length-1)*fraction)]??0).toFixed(3));
    const video=document.querySelector('video');
    const quality=video?.getVideoPlaybackQuality?.();
    return {
      p50RafMs:percentile(.5),p95RafMs:percentile(.95),p99RafMs:percentile(.99),
      longTasks:longTasks.length,longTaskDurationMs:Number(longTasks.reduce((sum,n)=>sum+n,0).toFixed(2)),
      videoDroppedFrames:quality?quality.droppedVideoFrames-initialDropped:null,
      videoTotalFrames:quality?quality.totalVideoFrames-initialFrames:null,
      canvasCount:document.querySelectorAll('canvas').length,
      webglContextCreates:(window as unknown as {__webglCreates?:number}).__webglCreates??0,
      reactCommits:startingCommits===undefined?null:(counters.__luminantsReactCommits??0)-startingCommits,
      webglDrawCalls:perf?(perf.draws-startingDraws):null,
      peakPendingRaf:perf?.peak??null,
      pendingRafAtEnd:perf?.pending??null
    };
  });
  const metrics=await session.send('Performance.getMetrics');
  await session.detach();
  const values=Object.fromEntries(metrics.metrics.map(({name,value})=>[name,value]));
  const duration=values.TaskDuration!==undefined&&begin.TaskDuration!==undefined?Math.max(0,values.TaskDuration-begin.TaskDuration):null;
  // CDP TaskDuration can include dispatch outside the RAF sample and must not
  // be converted to a utilization percentage using a nominal 2.4-second span.
  return {...sample,jsHeapUsedBytes:values.JSHeapUsedSize??null,
   taskDurationSeconds:duration===null?null:Number(duration.toFixed(3))};
}

test('collect reproducible browser-only UI performance evidence',async({page})=>{
  await page.addInitScript(()=>{
    const original=HTMLCanvasElement.prototype.getContext;
    const seen=new WeakSet<HTMLCanvasElement>();
    (window as unknown as {__webglCreates:number}).__webglCreates=0;
    const stats={pending:0,peak:0,draws:0};
    (window as unknown as {__luminantsPerf:typeof stats}).__luminantsPerf=stats;
    const nativeRaf=window.requestAnimationFrame.bind(window);
    const nativeCancel=window.cancelAnimationFrame.bind(window);
    const outstanding=new Set<number>();
    window.requestAnimationFrame=callback=>{
      const id=nativeRaf(time=>{outstanding.delete(id);stats.pending=outstanding.size;callback(time);});
      outstanding.add(id);
      stats.pending=outstanding.size;stats.peak=Math.max(stats.peak,stats.pending);
      return id;
    };
    window.cancelAnimationFrame=id=>{
      outstanding.delete(id);stats.pending=outstanding.size;nativeCancel(id);
    };
    for(const context of [window.WebGLRenderingContext,window.WebGL2RenderingContext]){
      if(!context)continue;
      for(const method of ['drawArrays','drawElements','drawArraysInstanced','drawElementsInstanced'] as const){
        const prototype=context.prototype as unknown as Record<string,Function>;
        const originalDraw=prototype[method];
        if(typeof originalDraw==='function')prototype[method]=function(...args:unknown[]){
          stats.draws++;
          return originalDraw.apply(this,args);
        };
      }
    }
    HTMLCanvasElement.prototype.getContext=function(type,...args){
      if((type==='webgl'||type==='webgl2'||type==='experimental-webgl')&&!seen.has(this)){
        seen.add(this);
        (window as unknown as {__webglCreates:number}).__webglCreates++;
      }
      return original.call(this,type,...args);
    } as typeof HTMLCanvasElement.prototype.getContext;
  });
  await page.goto('/');
  const lobby=await measure(page);
  // These variant runs isolate the cost of the existing viewer/video. Neither
  // alternative is applied as a new default or presented as a baseline gain.
  await page.evaluate(()=>window.dispatchEvent(new CustomEvent('luminants:mock-settings',{detail:{lobby:{skinAnimationEnabled:false}}})));
  const staticSkin=await measure(page);
  await page.evaluate(()=>window.dispatchEvent(new CustomEvent('luminants:mock-settings',{detail:{lobby:{videoEnabled:false}}})));
  const staticSkinPoster=await measure(page);
  // Re-enable effects before settings so the same persistent video continues
  // playing while React unmounts the SkinView3D for that tab.
  await page.evaluate(()=>window.dispatchEvent(new CustomEvent('luminants:mock-settings',{detail:{lobby:{videoEnabled:true,skinAnimationEnabled:true}}})));
  await page.waitForTimeout(300);
  await page.getByRole('navigation',{name:'Разделы'}).getByRole('button',{name:'Настройки'}).click();
  await expect(page.locator('.lobby-footer')).toHaveCount(0);
  const settings=await measure(page);
  await page.getByRole('tab',{name:'Графика'}).click();
  const graphics=await measure(page);
  const report={
    generatedAt:new Date().toISOString(),
    scope:'Isolated system Chrome + Vite DEV; not an MCEF/Minecraft performance result',
    viewport:'1280x720',
    cases:{lobby,staticSkin,staticSkinPoster,settings,graphics}
  };
  await writeFile(out,JSON.stringify(report,null,2)+'\n','utf8');
});
