import type { CSSProperties, ReactElement } from 'react';

export function LoadingOverlay(props: {
  active: boolean;
  fullscreen?: boolean;
  timeMs?: number;
  playing?: boolean;
  title: string;
  description: string;
  className?: string;
  style?: CSSProperties;
  onExitComplete?: () => void;
  onEnterComplete?: () => void;
}): ReactElement;
