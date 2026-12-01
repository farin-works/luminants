import { useEffect, useRef, useState } from 'react';
import { X } from 'lucide-react';
import { t } from './i18n';

type CloseLauncherDialogProps = {
  onDismiss: () => void;
  onConfirm: () => Promise<void>;
};

/** One explicit click confirms stopping Minecraft; never require a hold gesture. */
export function CloseLauncherDialog({ onDismiss, onConfirm }: CloseLauncherDialogProps) {
  const dialogRef = useRef<HTMLDialogElement>(null);
  const [confirming, setConfirming] = useState(false);
  const [error, setError] = useState(false);

  useEffect(() => {
    const dialog = dialogRef.current;
    if (dialog && !dialog.open) dialog.showModal();
    return () => { if (dialog?.open) dialog.close(); };
  }, []);

  const confirm = async () => {
    if (confirming) return;
    setConfirming(true);
    setError(false);
    try {
      await onConfirm();
    } catch {
      setConfirming(false);
      setError(true);
    }
  };

  return (
    <dialog ref={dialogRef} className="launcher-panel launcher-panel--compact launcher-close-dialog"
      aria-labelledby="launcher-close-title" aria-describedby="launcher-close-description"
      onCancel={event => { event.preventDefault(); if (!confirming) onDismiss(); }}>
      <header className="panel-header">
        <h2 id="launcher-close-title">{t.closeGame.title}</h2>
        <button className="panel-close" type="button" disabled={confirming}
          aria-label={t.closeGame.cancel} onClick={onDismiss}>
          <X size={18} aria-hidden="true" />
        </button>
      </header>
      <div className="panel-body launcher-close-dialog__body" id="launcher-close-description">
        <p>{t.closeGame.description}</p>
        <p className="launcher-close-dialog__warning">{t.closeGame.warning}</p>
      </div>
      <footer className="panel-footer launcher-close-dialog__footer">
        {error && <p role="alert" className="launcher-close-dialog__error">{t.closeGame.error}</p>}
        <button type="button" className="launcher-close-dialog__confirm"
          disabled={confirming} aria-label={t.closeGame.confirmButton} onClick={() => void confirm()}>
          {confirming ? t.closeGame.closing : t.closeGame.confirmButton}
        </button>
      </footer>
    </dialog>
  );
}
