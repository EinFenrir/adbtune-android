import type { ToastState } from '../types/adbtune';

interface ToastProps {
  toast: ToastState | null;
  visible: boolean;
}

export function Toast({ toast, visible }: ToastProps) {
  const cls = visible && toast ? `show ${toast.ok ? 'good' : 'bad'}` : '';
  return (
    <div id="toast" role="status" aria-live="polite" className={cls}>
      {toast?.text ?? ''}
    </div>
  );
}
