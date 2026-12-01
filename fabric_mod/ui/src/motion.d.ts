declare module '*LuminantsMotion.jsx' {
 import type {ComponentType} from 'react';
 export const LoadingOverlay:ComponentType<{active:boolean;title:string;description:string;playing?:boolean;fullscreen?:boolean;className?:string;style?:import('react').CSSProperties;onEnterComplete?:()=>void;onExitComplete?:()=>void}>;
}
