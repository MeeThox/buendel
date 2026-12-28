import { BatteryCharging, BatteryMedium, Monitor, Plus, ThermometerSun } from "lucide-react";
import { useEffect, useState } from "react";
import { list, number, room, send, size, type Peer, type Phone, type State } from "./api";
import { bunches, shade, Sheaf } from "./sheaf";
import { Action, Bar, Confirm, Sheet, useApp } from "./ui";
import { UpdateNotice } from "./update";

/** Erster Start: Dieses Gerät gehört noch zu keinem Bündel. */
export function Welcome() {
  const { state } = useApp();
  const [joining, setJoining] = useState(false);
  return (
    <main className="welcome">
      <Sheaf groups={bunches(state)} working={false} />
      <h1>Mehrere Geräte werden eine KI</h1>
      <p>
        Allein trägt {state.self.kind === "pc" ? "dieser PC" : "dieses Handy"} {size(room(state.self))} für ein Sprachmodell. Jedes weitere Handy und jeder PC
        in deinem Netz legt Speicher dazu, und größere, klügere Modelle passen hinein. Deine Fragen bleiben auf deinen Geräten.
      </p>
      <div className="buttons stacked">
        <Action kind="main" busyText="Wird angelegt" run={() => send("POST", "bundle")}>
          Neues Bündel anlegen
        </Action>
        <button type="button" className="button plain" onClick={() => setJoining(true)}>
          Einem Bündel beitreten
        </button>
      </div>
      {state.nearby.length > 0 && <p className="hint">In deinem Netz gefunden: {list(state.nearby)}</p>}
      <UpdateNotice />
      {joining && <Join onClose={() => setJoining(false)} />}
    </main>
  );
}

function Join({ onClose }: { onClose: () => void }) {
  const [code, setCode] = useState("");
  const [address, setAddress] = useState("");
  const letters = code.toUpperCase().replace(/[^A-Z0-9]/g, "").slice(0, 10);
  return (
    <Sheet title="Einem Bündel beitreten" onClose={onClose}>
      <label className="field">
        <span>Code vom anderen Gerät</span>
        <input
          className="code-input"
          value={letters.length > 5 ? `${letters.slice(0, 5)}-${letters.slice(5)}` : letters}
          onChange={(event) => setCode(event.target.value)}
          autoCapitalize="characters"
          autoComplete="off"
          spellCheck={false}
          data-focus
        />
      </label>
      <p className="hint">Du findest ihn dort unter Bündel, Gerät hinzufügen.</p>
      <details>
        <summary>Das Gerät wird nicht gefunden?</summary>
        <label className="field">
          <span>Adresse des anderen Geräts</span>
          <input value={address} onChange={(event) => setAddress(event.target.value)} placeholder="192.168.1.20" inputMode="url" />
        </label>
      </details>
      <div className="buttons">
        <Action
          kind="main"
          busyText="Sucht das Gerät"
          disabled={letters.length !== 10}
          run={() => send("POST", "bundle/join", { code: letters, address: address || undefined })}
        >
          Beitreten
        </Action>
      </div>
    </Sheet>
  );
}

type Paths = { goToModels: () => void; goToChat: () => void };

export function BundleScreen({ working, ...paths }: { working: boolean } & Paths) {
  const { state } = useApp();
  const [adding, setAdding] = useState(false);
  const groups = bunches(state);
  const online = state.peers.filter((peer) => peer.online && peer.info);
  const nothingFits = state.models.every((model) => model.fit === "NO");
  const memory = [state.self, ...online.map((peer) => peer.info!)].reduce((sum, phone) => sum + room(phone), 0);
  return (
    <main className="page">
      <Sheaf groups={groups} working={working} />
      <section className="summary">
        <h1>{online.length === 0 ? "Ein Gerät" : `${online.length + 1} Geräte`}, {size(memory)} für Modelle</h1>
        <Reach state={state} />
      </section>
      <UpdateNotice />
      <FirewallNotice />
      {(state.session || !nothingFits) && <Running {...paths} />}
      <section>
        <ul className="phones">
          <PhoneRow phone={state.self} name={state.self.name} here online />
          {state.peers.map((peer) => (
            <PhoneRow key={peer.id} phone={peer.info} name={peer.name} peer={peer} online={peer.online} />
          ))}
        </ul>
        {state.local && (
          <button type="button" className={`button wide ${nothingFits ? "main" : "plain"}`} onClick={() => setAdding(true)}>
            <Plus /> Gerät hinzufügen
          </button>
        )}
      </section>
      {adding && <AddPhone onClose={() => setAdding(false)} />}
    </main>
  );
}

/** Nur in Buendel.exe: Sperrt Windows die anderen Geräte aus, steht hier der Knopf dagegen. */
function FirewallNotice() {
  const windows = window.chrome?.webview;
  const [open, setOpen] = useState(true);
  useEffect(() => {
    if (!windows) return;
    const listen = (event: MessageEvent<{ firewall: boolean }>) => setOpen(event.data.firewall);
    windows.addEventListener("message", listen);
    windows.postMessage({ do: "stand" });
    return () => windows.removeEventListener("message", listen);
  }, [windows]);
  if (!windows || open) return null;
  return (
    <section className="running idle">
      <p>Die Windows-Firewall lässt andere Geräte nicht zu diesem PC durch.</p>
      <button type="button" className="button main" onClick={() => windows.postMessage({ do: "firewall" })}>Freigeben</button>
    </section>
  );
}

/** Sagt, was gerade geht und was das nächste Gerät bringen würde. */
function Reach({ state }: { state: State }) {
  const best = state.models.find((model) => model.recommended);
  const next = state.models.find((model) => model.fit === "NO");
  return (
    <p>
      {best ? `Das reicht bis ${best.name}.` : "Das reicht noch für kein Modell."}
      {next && ` Für ${next.name} fehlen noch ${size(next.missing)}.`}
    </p>
  );
}

function Running({ goToModels, goToChat }: Paths) {
  const { state } = useApp();
  const session = state.session;
  if (!session) {
    return (
      <section className="running idle">
        <p>Gerade läuft kein Modell.</p>
        <button type="button" className="button main" onClick={goToModels}>
          Modell wählen
        </button>
      </section>
    );
  }
  const model = state.models.find((m) => m.id === session.modelId);
  // Wer verteilt startet, leitet das Bündel, auch wenn alle Schichten auf einem schnelleren Gerät liegen.
  const carriers = session.mode === "SPLIT" ? session.members.filter((m) => m.until > m.from) : session.members;
  const only = carriers.length === 1 ? carriers[0]! : undefined;
  const thinking = session.members.filter((m) => m.phase === "READY").length;
  const newcomers = state.peers.filter((p) => p.online && p.compatible && !session.members.some((m) => m.id === p.id) && !session.spare.includes(p.id));
  const redo = () => send("POST", "run", { modelId: session.modelId, mode: session.mode, even: session.even });
  return (
    <section className="running">
      <h2>{model?.name}</h2>
      {session.phase === "STARTING" && (
        <>
          <p>{session.step || "Startet"}{session.progress !== undefined && `, ${Math.round(session.progress * 100)} %`}</p>
          <Bar value={session.progress} />
        </>
      )}
      {session.phase === "READY" && (
        <p>
          {only
            ? only.id === state.self.id ? "Läuft auf diesem Gerät." : `Läuft auf ${only.name}.`
            : session.mode === "SPLIT"
              ? `Ein Modell, verteilt auf ${carriers.length} Geräte. Jedes rechnet seine Schichten.`
              : thinking < session.members.length
                ? `${thinking} von ${session.members.length} Geräten sind bereit. Du kannst schon fragen, die übrigen kommen dazu.`
                : `${session.members.length} Geräte denken gleichzeitig über jede Frage nach. Eines fasst zusammen.`}
        </p>
      )}
      {session.phase === "FAILED" && <p className="problem">{session.error}</p>}
      <div className="buttons">
        {session.phase === "FAILED" && <Action kind="main" run={redo}>Noch einmal versuchen</Action>}
        {session.phase === "READY" && <button type="button" className="button main" onClick={goToChat}>Etwas fragen</button>}
        {session.phase === "READY" && session.mode === "SPLIT" && newcomers.length > 0 && (
          <Action run={redo}>Neu verteilen auf {session.members.length + newcomers.length} Geräte</Action>
        )}
        <Action run={() => send("POST", "stop")} busyText="Wird beendet">Beenden</Action>
      </div>
    </section>
  );
}

function PhoneRow({ phone, name, here, online, peer }: { phone?: Phone; name: string; here?: boolean; online: boolean; peer?: Peer }) {
  const { state } = useApp();
  const [forgetting, setForgetting] = useState(false);
  const session = state.session;
  const member = session?.members.find((m) => m.id === (phone?.id ?? peer?.id));
  const place = bunches(state).findIndex((group) => group.id === (phone?.id ?? peer?.id));
  const hot = online && phone && phone.thermal >= 3;

  let task = phone ? `${size(phone.budget)} von ${number(phone.ramTotal / 1e9)} GB${phone.card ? ` und ${size(phone.card.room)} Grafikkarte` : ""} dabei` : "";
  const onCard = member && member.card > 0 ? `${size(member.card)} auf der Grafikkarte` : "";
  if (member && session?.mode === "SPLIT" && session.layers > 0) {
    task = member.until > member.from ? `Schichten ${member.from + 1} bis ${member.until}, ${size(member.loaded || member.bytes)}${onCard && `, davon ${onCard}`}` : "Leitet das Bündel";
  } else if (member && session?.mode === "TEAM") {
    task = member.phase === "READY" ? (session.members.length > 1 ? "Denkt mit" : "Rechnet") + (onCard && `, ${onCard}`) : member.step;
  } else if (phone && session?.spare.includes(phone.id)) {
    task = "Bereit, wird für dieses Modell nicht gebraucht";
  }
  if (!online) task = "Nicht erreichbar. Ist die App dort offen und das WLAN an?";
  else if (peer && !peer.compatible) task = "Hat eine andere Fassung von Bündel. Installiere auf beiden dieselbe.";

  return (
    <li className="phone" data-online={online}>
      <span className="swatch" style={{ background: online && place >= 0 ? shade(place) : undefined }} />
      <div>
        <strong>{name}{here && <small> {state.local ? "dieses Gerät" : "verbunden"}</small>}</strong>
        <span>{task}</span>
        {hot && <span className="warm"><ThermometerSun /> Heiß, rechnet deshalb langsamer</span>}
      </div>
      {online && phone && phone.battery < 0 ? (
        <span className="battery"><Monitor /> PC</span>
      ) : online && phone ? (
        <span className="battery" data-low={phone.battery < 20 && !phone.charging}>
          {phone.charging ? <BatteryCharging /> : <BatteryMedium />}
          {phone.battery} %
        </span>
      ) : (
        state.local &&
        peer && (
          <button type="button" className="button quiet" onClick={() => setForgetting(true)}>
            Entfernen
          </button>
        )
      )}
      {forgetting && peer && (
        <Confirm
          title={`${name} entfernen?`}
          text="Das Gerät verschwindet aus deiner Liste. Meldet es sich mit demselben Code wieder, taucht es wieder auf."
          action="Entfernen"
          run={() => send("DELETE", `peers/${peer.id}`)}
          onClose={() => setForgetting(false)}
        />
      )}
    </li>
  );
}

function AddPhone({ onClose }: { onClose: () => void }) {
  const { state, notify } = useApp();
  const [before] = useState(state.peers.length);
  const [address, setAddress] = useState("");
  const joined = state.peers.slice(before);
  return (
    <Sheet title="Gerät hinzufügen" onClose={onClose}>
      <ol className="steps">
        <li>Installiere Bündel auf dem anderen Handy oder PC und verbinde es mit demselben Netz.</li>
        <li>Wähle dort „Einem Bündel beitreten“.</li>
        <li>
          Gib diesen Code ein:
          <output className="code">{state.code}</output>
        </li>
      </ol>
      <p className="hint" aria-live="polite">
        {joined.length > 0 ? `${list(joined.map((peer) => peer.name))} ${joined.length > 1 ? "sind" : "ist"} dabei.` : "Wer den Code kennt, darf dein Bündel benutzen. Gib ihn nur an eigene Geräte."}
      </p>
      <details>
        <summary>Das andere Gerät taucht nicht auf?</summary>
        <p className="hint">Manche Router trennen Geräte voneinander, zum Beispiel im Gast-WLAN. Die Adresse steht dort unter Einstellungen.</p>
        <label className="field">
          <span>Adresse des anderen Geräts</span>
          <input value={address} onChange={(event) => setAddress(event.target.value)} placeholder="192.168.1.20" inputMode="url" />
        </label>
        <Action
          disabled={!address.trim()}
          busyText="Verbindet"
          run={async () => {
            await send("POST", "peers", { address });
            notify("Verbunden");
          }}
        >
          Verbinden
        </Action>
      </details>
    </Sheet>
  );
}
