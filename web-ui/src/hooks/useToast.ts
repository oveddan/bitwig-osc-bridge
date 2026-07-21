import { createContext, useCallback, useContext, useRef, useState } from 'react';

export type ToastKind = 'ok' | 'err' | '';

interface ToastState {
  message: string;
  kind: ToastKind;
}

export interface ToastApi extends ToastState {
  toast: (message: string, kind?: ToastKind) => void;
}

const ToastContext = createContext<ToastApi | null>(null);

export function useToastState(): ToastApi {
  const [state, setState] = useState<ToastState>({ message: '', kind: '' });
  const timer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);

  const toast = useCallback((message: string, kind: ToastKind = '') => {
    setState({ message: message || '', kind: kind || '' });
    clearTimeout(timer.current);
    if (message) {
      timer.current = setTimeout(() => setState({ message: '', kind: '' }), 4000);
    }
  }, []);

  return { ...state, toast };
}

export { ToastContext };

export function useToast(): ToastApi {
  const ctx = useContext(ToastContext);
  if (!ctx) {
    throw new Error('useToast must be used within a ToastContext.Provider');
  }
  return ctx;
}
