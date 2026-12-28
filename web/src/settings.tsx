import { useState } from "react";
import { send, size } from "./api";
import { Programs } from "./programs";
import { Action, Confirm, useAndroid, useApp } from "./ui";
import { UpdateSettings } from "./update";

export function SettingsScreen() {
  const { state } = useApp();
  if (!state.local) {
    return (
      <main className="page settings">
        <header className="page-head">
          <h1>Einstellungen</h1>
          <p>Du bist im Browser mit {state.self.name} verbunden. Einstellungen änderst du dort in der App.</p>
        </header>
        <About />
      </main>
    );
  }
  return (
    <main className="page settings">
      <header className="page-head"><h1>Einstellungen</h1></header>
      <ThisPhone />
      <Background />
      {state.self.kind === "pc" && <OnThisPc />}
      <BrowserAccess />
      <UpdateSettings />
      <Leave />
      <About />
    </main>
  );
}

function ThisPhone() {
  const { state, act } = useApp();
  const [name, setName] = useState(state.self.name);
  const [share, setShare] = useState(state.share);
  const [clearing, setClearing] = useState(false);
  const locked = Boolean(state.session);
  return (
    <section>
      <h2>Dieses Gerät</h2>
      <label className="field">
        <span>Name im Bündel</span>
        <input value={name} maxLength={40} onChange={(event) => setName(event.target.value)} onBlur={() => name !== state.self.name && act(() => send("POST", "settings", { name }))} />
      </label>
      <label className="field">
        <span>Arbeitsspeicher für Modelle <output>{size((state.self.ramTotal * share) / 100)}</output></span>
        <input
          type="range" min={30} max={75} step={5} value={share} disabled={locked}
          onChange={(event) => setShare(Number(event.target.value))}
          onPointerUp={() => act(() => send("POST", "settings", { share }))}
          onKeyUp={() => act(() => send("POST", "settings", { share }))}
        />
      </label>
      <p className="hint">
        {locked ? "Das lässt sich ändern, sobald kein Modell mehr läuft." : `Mehr Speicher erlaubt größere Modelle. ${state.self.kind === "pc" ? "Wird der PC dabei langsam" : "Schließt Android die App von selbst"}, stell weniger ein.`}
      </p>
      {state.card && (
        <div className="line">
          <p>
            Grafikkarte
            <span className="hint">{state.card.name} {state.card.enabled ? "rechnet mit. Antworten kommen damit viel schneller." : "rechnet nicht mit und bleibt frei für Spiele."}</span>
          </p>
          <Action disabled={locked} run={() => send("POST", "settings", { card: !state.card!.enabled })}>
            {state.card.enabled ? "Ausschalten" : "Einschalten"}
          </Action>
        </div>
      )}
      {state.cacheBytes > 0 && (
        <div className="line">
          <p>Zwischengespeicherte Schichten<span className="hint">Damit startet ein verteiltes Modell beim nächsten Mal schneller.</span></p>
          <button type="button" className="button plain" onClick={() => setClearing(true)}>{size(state.cacheBytes)} löschen</button>
        </div>
      )}
      {clearing && (
        <Confirm
          title="Zwischenspeicher löschen?" action="Löschen" onClose={() => setClearing(false)}
          text="Beim nächsten Start eines verteilten Modells muss dieses Gerät seine Schichten neu über das Netz holen."
          run={() => send("DELETE", "cache")}
        />
      )}
    </section>
  );
}

/** Gerechnet wird nur, solange die App offen ist. Xiaomi bremst sie aber schon, wenn eine andere davor liegt. */
function Background() {
  const android = window.BuendelAndroid;
  const free = useAndroid(() => android?.unrestricted() ?? true);
  if (!android) return null;
  return (
    <section>
      <h2>Solange die App offen ist</h2>
      <div className="line">
        <p>Akku-Beschränkung<span className="hint">{free ? "Aus. Das Handy rechnet auch mit, während du etwas anderes machst." : "An. Android darf Bündel anhalten, sobald du etwas anderes machst."}</span></p>
        {!free && <button type="button" className="button main" onClick={() => android.askUnrestricted()}>Ausschalten</button>}
      </div>
      <p className="hint">Schließt du die App, hört dieses Handy sofort auf zu rechnen.</p>
    </section>
  );
}

function OnThisPc() {
  return (
    <section>
      <h2>In IntelliJ und anderen Programmen</h2>
      <p>Programme auf diesem PC können dein Bündel mitbenutzen, solange dieses Fenster offen ist. Läuft noch kein Modell, startet bei der ersten Frage das zuletzt benutzte.</p>
      <Programs base={`http://127.0.0.1:${location.port}`} />
    </section>
  );
}

function BrowserAccess() {
  const { state } = useApp();
  const pc = state.pc!;
  const address = `http://${state.address ?? "…"}`;
  return (
    <section>
      <h2>Im Browser benutzen</h2>
      <div className="line">
        <p>Zugriff aus deinem Netz<span className="hint">Diese Verbindung ist nicht verschlüsselt. Schalte sie nur im eigenen Netz ein.</span></p>
        <Action kind={pc.enabled ? "plain" : "main"} run={() => send("POST", "settings", { pcAccess: !pc.enabled })}>
          {pc.enabled ? "Ausschalten" : "Einschalten"}
        </Action>
      </div>
      {pc.enabled && (
        <>
          <dl className="facts">
            <dt>Im Browser öffnen</dt><dd>{address}</dd>
            <dt>PIN</dt><dd className="pin">{pc.pin}</dd>
          </dl>
          <details>
            <summary>Programme auf anderen Geräten verbinden</summary>
            <Programs base={address} />
          </details>
        </>
      )}
    </section>
  );
}

function About() {
  return (
    <section>
      <h2>Über diese App</h2>
      <p>Programmiert von Christian (Affe480)</p>
    </section>
  );
}

function Leave() {
  const { state } = useApp();
  const [leaving, setLeaving] = useState(false);
  return (
    <section>
      <h2>Bündel</h2>
      <dl className="facts">
        <dt>Code</dt><dd className="pin">{state.code}</dd>
        <dt>Adresse dieses Geräts</dt><dd>{state.address ?? "Kein Netz"}</dd>
      </dl>
      <button type="button" className="button danger" onClick={() => setLeaving(true)}>Bündel verlassen</button>
      {leaving && (
        <Confirm
          title="Bündel verlassen?" action="Verlassen" onClose={() => setLeaving(false)}
          text="Geladene Modelle und Gespräche bleiben auf diesem Gerät. Zum Zurückkommen brauchst du den Code von einem Gerät, das noch im Bündel ist."
          run={() => send("DELETE", "bundle")}
        />
      )}
    </section>
  );
}
