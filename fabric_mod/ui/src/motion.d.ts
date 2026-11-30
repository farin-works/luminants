declare module '*LuminantsMotion.jsx' {
 import type {ComponentType} from 'react';
 export const LuminantsLoader:ComponentType<{size?:number;playing?:boolean;label?:string}>;
 export const LuminantsReconnectOverlay:ComponentType<{active?:boolean;playing?:boolean;title?:string;description?:string}>;
}
