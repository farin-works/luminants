import {useSyncExternalStore} from 'react';
import type {Performance} from '../../bridge';
let current:Performance|undefined;
const listeners=new Set<()=>void>();
export function publishPerformance(next:Performance){current=next;for(const listener of listeners)listener();}
function subscribe(listener:()=>void){listeners.add(listener);return()=>{listeners.delete(listener);};}
export function usePerformance(){return useSyncExternalStore(subscribe,()=>current);}
