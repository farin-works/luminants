import {test,expect} from '@playwright/test';
import {fileURLToPath} from 'node:url';

const evidence=fileURLToPath(new URL('../../evidence/',import.meta.url));

async function openSettings(page:import('@playwright/test').Page){
  await page.goto('/');
  await page.getByRole('navigation',{name:'Разделы'}).getByRole('button',{name:'Настройки'}).click();
  await expect(page.getByText('Параметры Minecraft и интерфейса Luminants')).toBeVisible();
}

test('settings replaces the lobby DOM and opening lobby restores its primary controls',async({page})=>{
  await openSettings(page);
  await expect(page.getByRole('navigation',{name:'Разделы'})).toBeVisible();
  await expect(page.locator('.lobby-footer')).toHaveCount(0);
  await expect(page.getByText('FIND MATCH')).toHaveCount(0);
  await expect(page.locator('.modes')).toHaveCount(0);
  await expect(page.locator('.skin-model')).toHaveCount(0);
  await page.getByRole('button',{name:'Закрыть настройки'}).click();
  await expect(page.locator('.lobby-footer')).toBeVisible();
  await expect(page.getByText('FIND MATCH')).toBeVisible();
});

test('every category is navigable and the viewport has only one settings scrollbar',async({page})=>{
  await openSettings(page);
  for(const name of ['Общие','Управление','Графика','Звук']){
    await page.getByRole('tab',{name}).click();
    await expect(page.getByRole('tab',{name})).toHaveAttribute('data-state','active');
    await expect(page.locator('.settings-scroll')).toHaveCount(1);
  }
});

test('pointer drag and keyboard editing use the native Radix slider',async({page})=>{
  await openSettings(page);
  await page.getByRole('tab',{name:'Графика'}).click();
  const thumb=page.getByRole('slider').first();
  await expect(thumb).toBeVisible();
  const initial=Number(await thumb.getAttribute('aria-valuenow'));
  const rect=await thumb.locator('xpath=../..').boundingBox();
  expect(rect).not.toBeNull();
  await page.mouse.move(rect!.x+rect!.width*.17,rect!.y+rect!.height/2);
  await page.mouse.down();
  await page.mouse.move(rect!.x+rect!.width*.83,rect!.y+rect!.height/2,{steps:18});
  await page.mouse.move(rect!.x+rect!.width+90,rect!.y-30,{steps:5});
  await page.mouse.up();
  await expect.poll(async()=>Number(await thumb.getAttribute('aria-valuenow'))).not.toBe(initial);
  await thumb.focus();
  await page.keyboard.press('Home');
  const minimum=Number(await thumb.getAttribute('aria-valuenow'));
  await page.keyboard.press('End');
  const maximum=Number(await thumb.getAttribute('aria-valuenow'));
  expect(maximum).toBeGreaterThan(minimum);
  await page.keyboard.press('ArrowLeft');
  expect(Number(await thumb.getAttribute('aria-valuenow'))).toBeLessThan(maximum);
});

test('switch, select, apply and cancel preserve the confirmed snapshot',async({page})=>{
  await openSettings(page);
  await page.getByRole('tab',{name:'Графика'}).click();
  const video=page.getByRole('switch',{name:'Видеофон'});
  const initial=await video.getAttribute('aria-checked');
  await video.click();
  await expect(video).toHaveAttribute('aria-checked',initial==='true'?'false':'true');
  await page.getByRole('button',{name:'Отмена',exact:true}).click();
  await expect(video).toHaveAttribute('aria-checked',initial!);
  const quality=page.getByRole('combobox',{name:'Качество эффектов'});
  await quality.click();
  await expect(page.getByRole('option',{name:'Низкое'})).toBeVisible();
  await page.keyboard.press('Escape');
  await expect(page.getByRole('option',{name:'Низкое'})).toHaveCount(0);
  await expect(page.getByRole('heading',{name:'Настройки'})).toBeVisible();
  await quality.click();
  await page.getByRole('option',{name:'Низкое'}).click();
  await page.getByRole('button',{name:'Применить'}).click();
  await expect(page.getByText('Настройки сохранены в предпросмотре.')).toBeVisible();
  await page.getByRole('tab',{name:'Звук'}).click();
  await page.getByRole('tab',{name:'Графика'}).click();
  await expect(quality).toContainText('Низкое');
});

test('reset restores category defaults without touching other categories',async({page})=>{
  await openSettings(page);
  await page.getByRole('tab',{name:'Графика'}).click();
  const thumb=page.getByRole('slider',{name:'Лимит FPS в игре'});
  const initial=await thumb.getAttribute('aria-valuenow');
  await thumb.focus();
  await page.keyboard.press('Home');
  await expect(thumb).not.toHaveAttribute('aria-valuenow',initial!);
  await page.getByRole('button',{name:'Сбросить по умолчанию'}).click();
  await expect(page.getByRole('alertdialog')).toBeVisible();
  await page.getByRole('alertdialog').getByRole('button',{name:'Сбросить',exact:true}).click();
  await expect(thumb).toHaveAttribute('aria-valuenow',initial!);
});

test('fullscreen confirmation is dismissible without leaving settings',async({page})=>{
  await openSettings(page);
  await page.getByRole('tab',{name:'Графика'}).click();
  const fullscreen=page.getByRole('switch',{name:'Полноэкранный режим'});
  await fullscreen.click();
  await page.getByRole('button',{name:'Применить'}).click();
  await expect(page.getByRole('alertdialog')).toBeVisible();
  await page.keyboard.press('Escape');
  await expect(page.getByRole('heading',{name:'Настройки'})).toBeVisible();
  await expect(page.locator('.lobby-footer')).toHaveCount(0);
});

test('settings remain usable after repeated category changes and window resize',async({page})=>{
  await openSettings(page);
  for(const [width,height] of [[960,600],[1280,720],[1366,768],[1920,1080],[2560,1440],[3440,1440]]){
    await page.setViewportSize({width,height});
    await page.getByRole('tab',{name:'Графика'}).click();
    await page.getByRole('tab',{name:'Общие'}).click();
    const metrics=await page.locator('.settings-scroll').evaluate(el=>({
      scrollWidth:el.scrollWidth,clientWidth:el.clientWidth,
      scrollHeight:el.scrollHeight,clientHeight:el.clientHeight
    }));
    expect(metrics.scrollWidth).toBeLessThanOrEqual(metrics.clientWidth+2);
    expect(metrics.clientHeight).toBeGreaterThan(0);
  }
});

test('repeated open and close leaves one stable video and no hidden skin viewer or footer',async({page})=>{
  await page.goto('/');
  await page.locator('video').evaluate(video=>(video as HTMLVideoElement).dataset.testIdentity='persistent');
  for(let count=0;count<5;count++){
    await page.getByRole('navigation',{name:'Разделы'}).getByRole('button',{name:'Настройки'}).click();
    await expect(page.locator('.skin-model')).toHaveCount(0);
    await expect(page.locator('.lobby-footer')).toHaveCount(0);
    await expect(page.locator('video')).toHaveCount(1);
    await expect(page.locator('video[data-test-identity="persistent"]')).toHaveCount(1);
    await expect.poll(()=>page.locator('video').evaluate(video=>(video as HTMLVideoElement).paused)).toBe(false);
    await expect(page.getByRole('navigation',{name:'Разделы'})).toBeVisible();
    await page.getByRole('button',{name:'Закрыть настройки'}).click();
    await expect(page.locator('.lobby-footer')).toHaveCount(1);
    await expect(page.locator('.skin-model')).toHaveCount(1);
    await expect(page.locator('video[data-test-identity="persistent"]')).toHaveCount(1);
    expect(await page.locator('.skin-model canvas').count()).toBeLessThanOrEqual(1);
  }
});

test('cinematic background reaches original zoom without an expensive animated blur',async({page})=>{
  await page.goto('/');
  const scene=page.locator('.luminants-video-scene[data-cinematic="true"]');
  await expect(scene).toBeVisible();
  await expect.poll(()=>scene.evaluate(element=>{
    const transform=getComputedStyle(element).transform;
    return transform==='none'?1:new DOMMatrixReadOnly(transform).a;
  })).toBeGreaterThan(1.075);
  await expect(scene).toHaveCSS('filter','none');
});

test('native updates and telemetry during pointer drag do not overwrite the edited field',async({page})=>{
  await openSettings(page);
  await page.getByRole('tab',{name:'Графика'}).click();
  const thumb=page.getByRole('slider',{name:'Лимит FPS в игре'});
  const rect=await thumb.locator('xpath=../..').boundingBox();
  expect(rect).not.toBeNull();
  await page.mouse.move(rect!.x+rect!.width*.65,rect!.y+rect!.height/2);
  await page.mouse.down();
  await page.mouse.move(rect!.x+rect!.width*.82,rect!.y+rect!.height/2,{steps:15});
  const draftValue=await thumb.getAttribute('aria-valuenow');
  await page.evaluate(()=>{
    window.dispatchEvent(new CustomEvent('luminants:mock-settings',{detail:{native:{gameFps:40,renderDistance:18}}}));
    for(let i=0;i<20;i++)window.dispatchEvent(new CustomEvent('luminants:mock-performance',{detail:{minecraftFps:30+i,cefPaintFps:45,windowActive:true}}));
  });
  await expect(thumb).toHaveAttribute('aria-valuenow',draftValue!);
  await page.mouse.move(rect!.x+rect!.width+100,rect!.y-50,{steps:4});
  await page.mouse.up();
  await expect(thumb).not.toHaveAttribute('aria-valuenow','40');
  // An untouched field adopts an external native revision.
  await expect(page.getByRole('slider',{name:'Дальность прорисовки, чанки'})).toHaveAttribute('aria-valuenow','18');
});

test('stale apply keeps the draft, then saves after native revision refresh',async({page})=>{
  await openSettings(page);
  await page.getByRole('tab',{name:'Графика'}).click();
  const thumb=page.getByRole('slider',{name:'Лимит FPS в игре'});
  await thumb.focus();
  await page.keyboard.press('End');
  await expect(thumb).toHaveAttribute('aria-valuenow','260');
  await page.evaluate(()=>(window as unknown as {__luminantsTest:{setApplyDelay:(ms:number)=>void}}).__luminantsTest.setApplyDelay(450));
  await page.getByRole('button',{name:'Применить'}).click();
  await page.waitForTimeout(100);
  await page.evaluate(()=>window.dispatchEvent(new CustomEvent('luminants:mock-settings',{detail:{native:{gameFps:90}}})));
  await expect(page.getByText(/Настройки изменились в Minecraft/)).toBeVisible();
  await expect(thumb).toHaveAttribute('aria-valuenow','260');
  await page.getByRole('button',{name:'Применить'}).click();
  await expect(page.getByText('Настройки сохранены в предпросмотре.')).toBeVisible();
  await expect(thumb).toHaveAttribute('aria-valuenow','260');
});

test('visual evidence for four settings categories and lobby',async({page})=>{
  await page.goto('/');
  await page.screenshot({path:evidence+'lobby-browser-after.png',fullPage:true});
  await openSettings(page);
  for(const [category,file] of [
    ['Общие','settings-general-1280.png'],
    ['Управление','settings-controls-1280.png'],
    ['Графика','settings-graphics-1280.png'],
    ['Звук','settings-sound-1280.png']
  ]as const){
    await page.getByRole('tab',{name:category}).click();
    await page.screenshot({path:evidence+file,fullPage:true});
  }
});
