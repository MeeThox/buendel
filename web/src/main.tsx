import "@fontsource-variable/instrument-sans";
import { Boxes, MessageSquare, MonitorSmartphone, Settings } from "lucide-react";
import { StrictMode, useCallback, useMemo, useRef, useState } from "react";
import { createRoot } from "react-dom/client";
import { login, useLive, type Live } from "./api";
import { BundleScreen, Welcome } from "./bundle";
import { ChatScreen, TalkList, useChat } from "./chat";
import { ModelsScreen } from "./models";
import { SettingsScreen } from "./settings";
import "./styles.css";
import { AppProvider } from "./ui";

const TABS = [
  { id: "chat", label: "Chat", icon: MessageSquare },
  { id: "bundle", label: "Bündel", icon: MonitorSmartphone },
  { id: "models", label: "Modelle", icon: Boxes },
  { id: "settings", label: "Einstellungen", icon: Settings },
] as const;
type Tab = (typeof TABS)[number]["id"];

function App() {
  const live = useLive();
  if (live.problem?.status === 401 && !window.BuendelAndroid) return <Login live={live} />;
  if (!live.state) return <main className="blank">{live.problem && <p>{live.problem.message}</p>}</main>;
  return <Shell live={live} />;
}

function Shell({ live }: { live: Live }) {
  const state = live.state!;
  const { refresh } = live;
  const chat = useChat();
  const [tab, setTab] = useState<Tab>(state.session?.phase === "READY" ? "chat" : "bundle");
  const [toast, setToast] = useState<{ text: string; bad: boolean }>();
  const timer = useRef(0);

  const flash = useCallback((text: string, bad: boolean) => {
    window.clearTimeout(timer.current);
    setToast({ text, bad });
    timer.current = window.setTimeout(() => setToast(undefined), bad ? 7000 : 2500);
  }, []);
  const notify = useCallback((text: string) => flash(text, false), [flash]);
  const act = useCallback(
    async (action: () => Promise<unknown>) => {
      try {
        await action();
        await refresh();
        return true;
      } catch (error) {
        flash((error as Error).message, true);
        return false;
      }
    },
    [flash, refresh],
  );
  const app = useMemo(() => ({ state, act, notify }), [state, act, notify]);
  const toModels = () => setTab("models");
  const outside = state.local && !state.code;

  return (
    <AppProvider value={app}>
      {outside ? (
        <Welcome />
      ) : (
        <div className="shell">
          <nav className="tabs">
            {TABS.map(({ id, label, icon: Icon }) => (
              <button key={id} type="button" aria-current={tab === id ? "page" : undefined} onClick={() => setTab(id)}>
                <Icon /> <span>{label}</span>
              </button>
            ))}
            <div className="side-talks wide-only"><TalkList chat={chat} onPick={() => setTab("chat")} /></div>
          </nav>
          {tab === "chat" && <ChatScreen chat={chat} goToModels={toModels} />}
          {tab === "bundle" && <BundleScreen working={chat.working} goToModels={toModels} goToChat={() => setTab("chat")} />}
          {tab === "models" && <ModelsScreen started={() => setTab("bundle")} />}
          {tab === "settings" && <SettingsScreen />}
        </div>
      )}
      {live.problem && <div className="toast bad" role="alert">{live.problem.message}</div>}
      {toast && !live.problem && <div className={`toast ${toast.bad ? "bad" : ""}`} role={toast.bad ? "alert" : "status"}>{toast.text}</div>}
    </AppProvider>
  );
}

/** Anmeldung in einem Browser. */
function Login({ live }: { live: Live }) {
  const [pin, setPin] = useState("");
  const [problem, setProblem] = useState("");
  return (
    <main className="welcome">
      <h1>Mit deinem Bündel verbinden</h1>
      <p>Die PIN steht in der App unter Einstellungen, Im Browser benutzen.</p>
      <form
        onSubmit={async (event) => {
          event.preventDefault();
          try {
            await login(pin);
            await live.refresh();
          } catch (error) {
            setProblem((error as Error).message);
            setPin("");
          }
        }}
      >
        <label className="field">
          <span>PIN</span>
          <input className="code-input" value={pin} onChange={(event) => setPin(event.target.value.replace(/\D/g, "").slice(0, 6))} inputMode="numeric" autoComplete="one-time-code" autoFocus />
        </label>
        {problem && <p className="problem" role="alert">{problem}</p>}
        <button type="submit" className="button main" disabled={pin.length !== 6}>Verbinden</button>
      </form>
    </main>
  );
}

createRoot(document.getElementById("root")!).render(
  <StrictMode>
    <App />
  </StrictMode>,
);
