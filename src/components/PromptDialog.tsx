import { useEffect, useRef, useState } from 'react';

export interface ConfirmRequest {
  kind: 'confirm';
  message: string;
  confirmLabel?: string;
  danger?: boolean;
  onResolve: (accepted: boolean) => void;
}

export interface PromptRequest {
  kind: 'prompt';
  message: string;
  defaultValue?: string;
  placeholder?: string;
  confirmLabel?: string;
  onResolve: (value: string | null) => void;
}

export type ModalPromptRequest = ConfirmRequest | PromptRequest;

interface PromptDialogProps {
  request: ModalPromptRequest | null;
}

export function PromptDialog({ request }: PromptDialogProps) {
  const ref = useRef<HTMLDialogElement>(null);
  const inputRef = useRef<HTMLInputElement>(null);
  const [value, setValue] = useState('');

  useEffect(() => {
    const dlg = ref.current;
    if (!dlg) return;
    if (request) {
      setValue(request.kind === 'prompt' ? (request.defaultValue ?? '') : '');
      if (!dlg.open) dlg.showModal();
      if (request.kind === 'prompt') {
        window.setTimeout(() => {
          inputRef.current?.focus();
          inputRef.current?.select();
        }, 0);
      }
    } else if (dlg.open) {
      dlg.close();
    }
  }, [request]);

  const handleCancel = () => {
    if (!request) return;
    if (request.kind === 'confirm') request.onResolve(false);
    else request.onResolve(null);
  };

  const handleAccept = () => {
    if (!request) return;
    if (request.kind === 'confirm') request.onResolve(true);
    else request.onResolve(value);
  };

  return (
    <dialog
      ref={ref}
      onCancel={(e) => {
        e.preventDefault();
        handleCancel();
      }}
      onClick={(e) => {
        if (e.target === ref.current) handleCancel();
      }}
    >
      {request && (
        <form
          onSubmit={(e) => {
            e.preventDefault();
            handleAccept();
          }}
        >
          <div className="dlgHead">
            <b>{request.kind === 'confirm' ? 'Confirm' : 'Input'}</b>
            <button type="button" className="icon" onClick={handleCancel} aria-label="Close">
              &times;
            </button>
          </div>
          <p className="modalText">{request.message}</p>
          {request.kind === 'prompt' && (
            <div style={{ marginTop: 12 }}>
              <input
                ref={inputRef}
                type="text"
                value={value}
                placeholder={request.placeholder}
                onChange={(e) => setValue(e.target.value)}
                autoComplete="off"
              />
            </div>
          )}
          <div className="dlgFooter">
            <button type="button" onClick={handleCancel}>
              Cancel
            </button>
            <button
              type="submit"
              className={request.kind === 'confirm' && request.danger ? 'danger' : 'primary'}
            >
              {request.confirmLabel ?? 'OK'}
            </button>
          </div>
        </form>
      )}
    </dialog>
  );
}
