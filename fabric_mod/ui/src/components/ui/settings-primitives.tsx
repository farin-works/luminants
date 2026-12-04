// Adapted from shadcn/ui New York Radix registry; local classes map to the Luminants Design Kit.
import type {ComponentProps,ReactNode} from 'react';
import {Slot} from '@radix-ui/react-slot';
import * as SliderPrimitive from '@radix-ui/react-slider';
import * as SelectPrimitive from '@radix-ui/react-select';
import * as SwitchPrimitive from '@radix-ui/react-switch';
import * as TabsPrimitive from '@radix-ui/react-tabs';
import * as AlertDialogPrimitive from '@radix-ui/react-alert-dialog';
import {Check,ChevronDown} from 'lucide-react';
import {cva} from 'class-variance-authority';
import {clsx} from 'clsx';
import {twMerge} from 'tailwind-merge';
const cn=(...classes:Parameters<typeof clsx>)=>twMerge(clsx(...classes));
const buttonVariants=cva('lm-settings-button tw:inline-flex tw:items-center tw:justify-center tw:gap-2 tw:shrink-0',{variants:{variant:{default:'settings-apply',outline:'',ghost:'settings-ghost'}},defaultVariants:{variant:'outline'}});
export function Button({className,variant,asChild=false,...props}:ComponentProps<'button'>&{variant?:'default'|'outline'|'ghost';asChild?:boolean}){const Comp=asChild?Slot:'button';return <Comp data-slot="button" type="button" className={cn(buttonVariants({variant}),className)} {...props}/>;}
export function Slider({className,...props}:ComponentProps<typeof SliderPrimitive.Root>){return <SliderPrimitive.Root data-slot="slider" className={cn('lm-slider tw:flex tw:items-center tw:relative tw:touch-none tw:select-none',className)} {...props}><SliderPrimitive.Track data-slot="slider-track" className="lm-slider-track"><SliderPrimitive.Range data-slot="slider-range" className="lm-slider-range"/></SliderPrimitive.Track><SliderPrimitive.Thumb data-slot="slider-thumb" className="lm-slider-thumb" aria-label={props['aria-label']}/></SliderPrimitive.Root>;}
export function Switch(props:ComponentProps<typeof SwitchPrimitive.Root>){return <SwitchPrimitive.Root data-slot="switch" className="lm-switch tw:inline-flex tw:items-center tw:shrink-0" {...props}><SwitchPrimitive.Thumb data-slot="switch-thumb" className="lm-switch-thumb"/></SwitchPrimitive.Root>;}
export function Select({value,onValueChange,disabled,label,options}:{value:string;onValueChange:(v:string)=>void;disabled?:boolean;label:string;options:{value:string;label:string;disabled?:boolean}[]}){return <SelectPrimitive.Root value={value} onValueChange={onValueChange} disabled={disabled}><SelectPrimitive.Trigger data-slot="select-trigger" className="lm-select-trigger" aria-label={label}><SelectPrimitive.Value/><SelectPrimitive.Icon asChild><ChevronDown size={15}/></SelectPrimitive.Icon></SelectPrimitive.Trigger><SelectPrimitive.Portal><SelectPrimitive.Content data-slot="select-content" className="lm-select-content" position="popper" sideOffset={4}><SelectPrimitive.Viewport><SelectPrimitive.Group>{options.map(option=><SelectPrimitive.Item data-slot="select-item" key={option.value} value={option.value} disabled={option.disabled} className="lm-select-item"><SelectPrimitive.ItemText>{option.label}</SelectPrimitive.ItemText><SelectPrimitive.ItemIndicator><Check size={14}/></SelectPrimitive.ItemIndicator></SelectPrimitive.Item>)}</SelectPrimitive.Group></SelectPrimitive.Viewport></SelectPrimitive.Content></SelectPrimitive.Portal></SelectPrimitive.Root>;}
export function Tabs(props:ComponentProps<typeof TabsPrimitive.Root>){return <TabsPrimitive.Root data-slot="tabs" {...props}/>;}
export function TabsList(props:ComponentProps<typeof TabsPrimitive.List>){return <TabsPrimitive.List data-slot="tabs-list" {...props}/>;}
export function TabsTrigger(props:ComponentProps<typeof TabsPrimitive.Trigger>){return <TabsPrimitive.Trigger data-slot="tabs-trigger" {...props}/>;}
export function TabsContent(props:ComponentProps<typeof TabsPrimitive.Content>){return <TabsPrimitive.Content data-slot="tabs-content" {...props}/>;}
export function ConfirmDialog({open,onOpenChange,title,description,children}:{open:boolean;onOpenChange:(open:boolean)=>void;title:string;description:string;children:ReactNode}){return <AlertDialogPrimitive.Root open={open} onOpenChange={onOpenChange}><AlertDialogPrimitive.Portal><AlertDialogPrimitive.Overlay data-slot="alert-dialog-overlay" className="lm-dialog-overlay"/><AlertDialogPrimitive.Content data-slot="alert-dialog-content" className="lm-dialog-content"><AlertDialogPrimitive.Title>{title}</AlertDialogPrimitive.Title><AlertDialogPrimitive.Description>{description}</AlertDialogPrimitive.Description><div className="lm-dialog-actions">{children}</div></AlertDialogPrimitive.Content></AlertDialogPrimitive.Portal></AlertDialogPrimitive.Root>;}
export const DialogCancel=AlertDialogPrimitive.Cancel;
