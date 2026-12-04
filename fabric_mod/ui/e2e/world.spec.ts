import {test,expect,type Page} from '@playwright/test';

type WorldSeam={
 worldCalls:()=>number;
 setWorldDelay:(milliseconds:number)=>void;
 failNextWorld:(message:string)=>void;
 resetWorld:()=>void;
 getState:()=>{testWorldPending?:boolean};
};
const seam=(page:Page)=>page.evaluateHandle<WorldSeam>(()=>
 (window as unknown as {__luminantsTest:WorldSeam}).__luminantsTest
);
async function openLobby(page:Page){
 await page.goto('/');
 // F9's developer control intentionally overlaps the footer in preview.
 await expect(page.locator('.dev')).toBeVisible();
 await page.keyboard.press('F9');
 await expect(page.locator('.dev')).toHaveCount(0);
}

test('FIND MATCH starts one mock world and waits for IPC acceptance before world loading',async({page})=>{
 await openLobby(page);
 const controls=await seam(page);
 await controls.evaluate(value=>value.setWorldDelay(400));
 const find=page.locator('.footer-find');
 await expect(find).toBeEnabled();
 await expect(find).toHaveAttribute('title',/локальный Superflat/);
 await page.evaluate(()=>{
  const button=document.querySelector<HTMLButtonElement>('.footer-find')!;
  button.click();button.click();button.click();
 });
 await expect(find).toBeDisabled();
 await expect(page.locator('.world-loading')).toContainText('ПОДГОТОВКА МИРА');
 await expect.poll(()=>controls.evaluate(value=>value.worldCalls())).toBe(1);
 await expect(page.locator('.world-loading')).toContainText('СОЗДАНИЕ ЛОКАЛЬНОГО МИРА');
 await expect(page.locator('.lobby-surface')).toHaveAttribute('inert','');
 await expect.poll(()=>page.locator('video').evaluate(video=>(video as HTMLVideoElement).paused)).toBe(true);
 await expect(page.locator('.skin-model')).toHaveCount(0);
 expect(await controls.evaluate(value=>value.getState().testWorldPending)).toBe(true);
 await page.waitForTimeout(100);
 expect(await controls.evaluate(value=>value.worldCalls())).toBe(1);
 await controls.dispose();
});

test('native creation errors restore Play and allow a second attempt',async({page})=>{
 await openLobby(page);
 const controls=await seam(page);
 await controls.evaluate(value=>{value.setWorldDelay(40);value.failNextWorld('Невозможно открыть сохранение');});
 await page.locator('.footer-find').click();
 await expect(page.locator('.world-loading')).toHaveCount(0);
 await expect(page.locator('.native-notice')).toContainText('Невозможно открыть сохранение');
 await expect(page.locator('.footer-find')).toBeEnabled();
 expect(await controls.evaluate(value=>value.worldCalls())).toBe(1);
 await page.locator('.footer-find').click();
 await expect(page.locator('.world-loading')).toContainText('СОЗДАНИЕ ЛОКАЛЬНОГО МИРА');
 expect(await controls.evaluate(value=>value.worldCalls())).toBe(2);
 await controls.dispose();
});

test('returning from a mock world preserves the current UI session and shared video',async({page})=>{
 await openLobby(page);
 const controls=await seam(page);
 await page.locator('video').evaluate(video=>(video as HTMLVideoElement).dataset.identity='same-video');
 await page.locator('.footer-find').click();
 await expect(page.locator('.world-loading')).toContainText('СОЗДАНИЕ ЛОКАЛЬНОГО МИРА');
 await controls.evaluate(value=>value.resetWorld());
 await expect(page.locator('.world-loading')).toHaveCount(0);
 await expect(page.locator('.footer-find')).toBeEnabled();
 await expect.poll(()=>page.locator('video').evaluate(video=>(video as HTMLVideoElement).paused)).toBe(false);
 await expect(page.getByRole('navigation',{name:'Разделы'}).getByRole('button',{name:'Играть'})).toHaveAttribute('aria-current','page');
 await expect(page.locator('video[data-identity="same-video"]')).toHaveCount(1);
 await expect(page.locator('.app')).toHaveAttribute('data-startup','ready');
 await controls.dispose();
});

test('Settings cannot start a world and does not mount match controls',async({page})=>{
 await openLobby(page);
 const controls=await seam(page);
 await page.getByRole('navigation',{name:'Разделы'}).getByRole('button',{name:'Настройки'}).click();
 await expect(page.locator('.footer-find')).toHaveCount(0);
 await expect(page.locator('video')).toHaveCount(1);
 expect(await controls.evaluate(value=>value.worldCalls())).toBe(0);
 await page.getByRole('navigation',{name:'Разделы'}).getByRole('button',{name:'Играть'}).click();
 await expect(page.locator('.footer-find')).toBeEnabled();
 await controls.dispose();
});
