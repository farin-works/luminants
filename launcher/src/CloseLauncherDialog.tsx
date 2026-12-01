import { useEffect, useRef, useState, type KeyboardEvent, type PointerEvent } from 'react';
import { X } from 'lucide-react';
import { t } from './i18n';

const HOLD_DURATION_MS = 300;

type CloseLauncherDialogProps = {
  onDismiss: () => void;
  onConfirm: () => Promise<void>;
};

/** The native close gate remains active until the confirmed IPC exits the app. */
export function CloseLauncherDialog({ onDismiss, onConfirm }: CloseLauncherDialogProps) {
  const dialogRef = useRef<HTMLDialogElement>(null);
  const holdTimer = useRef<number | null>(null);
  const holdingRef = useRef(false);
  const confirmedRef = useRef(false);
  const [holding, setHolding] = useState(false);
  const [confirming, setConfirming] = useState(false);
  const [error, setError] = useState(false);

  const cancelHold = () => {
    holdingRef.current = false;
    if (holdTimer.current !== null) window.clearTimeout(holdTimer.current);
    holdTimer.current = null;
    setHolding(false);
  };

  const startHold = () => {
    if (holdingRef.current || confirmedRef.current) return;
    setError(false);
    holdingRef.current = true;
    setHolding(true);
    holdTimer.current = window.setTimeout(() => {
      holdTimer.current = null;
      if (!holdingRef.current || confirmedRef.current) return;
      confirmedRef.current = true;
      holdingRef.current = false;
      setHolding(false);
      setConfirming(true);
      void onConfirm().catch(() => {
        confirmedRef.current = false;
        setConfirming(false);
        setError(true);
      });
    }, HOLD_DURATION_MS);
  };

  useEffect(() => {
    const dialog = dialogRef.current;
    if (dialog && !dialog.open) dialog.showModal();
    return () => {
      holdingRef.current = false;
      if (holdTimer.current !== null) window.clearTimeout(holdTimer.current);
      if (dialog?.open) dialog.close();
    };
  }, []);

  const onPointerStart = (event: PointerEvent<HTMLButtonElement>) => {
    if (event.button !== 0) return;
    startHold();
  };
  const onKeyStart = (event: KeyboardEvent<HTMLButtonElement>) => {
    if (event.key !== ' ' && event.key !== 'Enter') return;
    event.preventDefault();
    if (!event.repeat) startHold();
  };
  const onKeyEnd = (event: KeyboardEvent<HTMLButtonElement>) => {
    if (event.key !== ' ' && event.key !== 'Enter') return;
    event.preventDefault();
    cancelHold();
  };

  return (
    <dialog ref={dialogRef} className="launcher-panel launcher-panel--compact launcher-close-dialog"
      aria-labelledby="launcher-close-title" aria-describedby="launcher-close-description"
      onCancel={event => { event.preventDefault(); if (!confirming) { cancelHold(); onDismiss(); } }}>
      <header className="panel-header">
        <h2 id="launcher-close-title">{t.closeGame.title}</h2>
        <button className="panel-close" type="button" disabled={confirming}
          aria-label={t.closeGame.cancel} onClick={() => { cancelHold(); onDismiss(); }}>
          <X size={18} aria-hidden="true" />
        </button>
      </header>
      <div className="panel-body launcher-close-dialog__body" id="launcher-close-description">
        <p>{t.closeGame.description}</p>
        <p className="launcher-close-dialog__warning">{t.closeGame.warning}</p>
      </div>
      <footer className="panel-footer launcher-close-dialog__footer">
        {error && <p role="alert" className="launcher-close-dialog__error">{t.closeGame.error}</p>}
        <button type="button" className={`launcher-close-dialog__confirm${holding ? ' is-holding' : ''}`}
          disabled={confirming} aria-label={t.closeGame.holdHint}
          onPointerDown={onPointerStart} onPointerUp={cancelHold}
          onPointerCancel={cancelHold} onPointerLeave={cancelHold}
          onKeyDown={onKeyStart} onKeyUp={onKeyEnd} onBlur={cancelHold}
          onContextMenu={event => event.preventDefault()} onClick={event => event.preventDefault()}>
          <span className="launcher-close-dialog__hold-fill" aria-hidden="true" />
          <span className="launcher-close-dialog__confirm-label">{confirming ? t.closeGame.closing : t.closeGame.holdButton}</span>
        </button>
      </footer>
    </dialog>
  );
}
