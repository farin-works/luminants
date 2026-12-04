import {test,expect} from '@playwright/test';
import {writeFile} from 'node:fs/promises';
import {fileURLToPath} from 'node:url';

const out=fileURLToPath(new URL('../../evidence/browser-performance.json',import.meta.url));

type Sample={
  p50RafMs:number;p95RafMs:number;p99RafMs:number;
  longTasks:number;longTaskDurationMs:number;
  videoDroppedFrames:number|null;videoTotalFrames:number|null;
  webglContextCreates:number;canvasCount:number;
  jsHeapUsedBytes:number|null;taskDurationSeconds:number|null;
};

async function measure(page:import('@playwright/test').Page):Promise<Sample>{
  const session=await page.context().newCDPSession(page);
  await session.send('Performance.enable');
  const sample=await page.evaluate(async()=>{
    const raf:number[]=[];
    const longTasks:number[]=[];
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
      webglContextCreates:(window as unknown as {__webglCreates?:number}).__webglCreates??0
    };
  });
  const metrics=await session.send('Performance.getMetrics');
  await session.detach();
  const values=Object.fromEntries(metrics.metrics.map(({name,value})=>[name,value]));
  return {...sample,jsHeapUsedBytes:values.JSHeapUsedSize??null,taskDurationSeconds:values.TaskDuration??null};
}

test('collect reproducible browser-only UI performance evidence',async({page})=>{
  await page.addInitScript(()=>{
    const original=HTMLCanvasElement.prototype.getContext;
    const seen=new WeakSet<HTMLCanvasElement>();
    (window as unknown as {__webglCreates:number}).__webglCreates=0;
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
  // Re-enable the normal effects before entering settings, so the settings
  // sample proves intentional video pause rather than merely disabled video.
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
