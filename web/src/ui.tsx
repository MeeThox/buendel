import { X } from "lucide-react";
import { createContext, useCallback, useContext, useEffect, useRef, useState, type ReactNode } from "react";
import type { State } from "./api";

type AppContext = {
  state: State;
  /** Führt eine Aktion aus und zeigt es an, falls sie scheitert. */
  act: (action: () => Promise<unknown>) => Promise<boolean>;
  notify: (text: string) => void;
};

const Context = createContext<AppContext | null>(null);
export const AppProvider = Context.Provider;
export const useApp = () => useContext(Context)!;

/** Fragt die App noch einmal, sobald man aus den Einstellungen von Android zurückkommt. */
export function useAndroid<T>(read: () => T): T {
  const [value, setValue] = useState(read);
  useEffect(() => {
    const look = () => setValue(read());
    document.addEventListener("visibilitychange", look);
    window.addEventListener("focus", look);
    return () => {
      document.removeEventListener("visibilitychange", look);
      window.removeEventListener("focus", look);
    };
  }, []);
  return value;
}

/** Ein Knopf, der gesperrt bleibt, bis seine Aktion fertig ist. */
export function Action({
  run,
  children,
  kind = "plain",
  busyText,
  disabled,
}: {
  run: () => Promise<unknown>;
  children: ReactNode;
  kind?: "main" | "plain" | "quiet" | "danger";
  busyText?: string;
  disabled?: boolean;
}) {
  const { act } = useApp();
  const [busy, setBusy] = useState(false);
  return (
    <button
      type="button"
      className={`button ${kind}`}
      disabled={busy || disabled}
      onClick={async () => {
        setBusy(true);
        await act(run);
        setBusy(false);
      }}
    >
      {busy && busyText ? busyText : children}
    </button>
  );
}

/** Fenster, die offen sind. Die Zurück-Taste schließt das oberste. */
const open: (() => void)[] = [];
window.buendelBack = () => {
  const close = open.at(-1);
  close?.();
  return close !== undefined;
};

export function Sheet({ title, onClose, children }: { title: string; onClose: () => void; children: ReactNode }) {
  const dialog = useRef<HTMLDialogElement>(null);
  const close = useRef(onClose);
  close.current = onClose;
  useEffect(() => {
    dialog.current?.showModal();
    // showModal setzt den Fokus sonst auf den Schließen-Knopf.
    dialog.current?.querySelector<HTMLElement>("[data-focus]")?.focus();
    const entry = () => close.current();
    open.push(entry);
    return () => {
      open.splice(open.indexOf(entry), 1);
    };
  }, []);
  return (
    <dialog
      ref={dialog}
      className="sheet"
      aria-label={title}
      onCancel={(event) => {
        event.preventDefault();
        onClose();
      }}
      onClick={(event) => event.target === dialog.current && onClose()}
    >
      <div className="sheet-body">
        <header>
          <h2>{title}</h2>
          <button type="button" className="icon-button" aria-label="Schließen" onClick={onClose}>
            <X />
          </button>
        </header>
        {children}
      </div>
    </dialog>
  );
}

/** Rückfrage vor etwas, das sich nicht zurücknehmen lässt. */
export function Confirm({ title, text, action, run, onClose }: { title: string; text: string; action: string; run: () => Promise<unknown>; onClose: () => void }) {
  return (
    <Sheet title={title} onClose={onClose}>
      <p>{text}</p>
      <div className="buttons">
        <Action kind="danger" run={async () => { await run(); onClose(); }}>
          {action}
        </Action>
        <button type="button" className="button plain" onClick={onClose}>
          Abbrechen
        </button>
      </div>
    </Sheet>
  );
}

export function Bar({ value }: { value?: number }) {
  return (
    <div className="bar" role="progressbar" aria-valuenow={value === undefined ? undefined : Math.round(value * 100)} data-open={value === undefined}>
      <span style={{ width: `${(value ?? 0.3) * 100}%` }} />
    </div>
  );
}

export function Copy({ text }: { text: string }) {
  const { notify } = useApp();
  const copy = useCallback(async () => {
    try {
      await navigator.clipboard.writeText(text);
    } catch {
      // Im Browser am PC gibt es ohne HTTPS keine Zwischenablage. Der alte Weg geht noch.
      const field = document.createElement("textarea");
      field.value = text;
      document.body.append(field);
      field.select();
      document.execCommand("copy");
      field.remove();
    }
    notify("Kopiert");
  }, [text, notify]);
  return (
    <button type="button" className="button quiet" onClick={copy}>
      Kopieren
    </button>
  );
}
