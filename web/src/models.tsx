import { useState } from "react";
import { list, send, size, type Mode, type Model } from "./api";
import { PictureModel } from "./pictures";
import { Action, Bar, Confirm, Sheet, useAndroid, useApp } from "./ui";

export function ModelsScreen({ started }: { started: () => void }) {
  const { state } = useApp();
  return (
    <main className="page">
      <header className="page-head">
        <h1>Modelle</h1>
        <p>Von schnell bis stark. Je mehr Geräte im Bündel sind, desto weiter nach unten kommst du.</p>
      </header>
      <ul className="models">
        {state.models.map((model) => (
          <ModelRow key={model.id} model={model} started={started} />
        ))}
      </ul>
      <PictureModel />
      <p className="hint">Frei auf diesem Gerät: {size(state.self.diskFree)}. Ein Modell lädst du nur einmal, danach läuft es ohne Internet.</p>
      <Keep />
    </main>
  );
}

/** Android löscht mit der App auch ihre Modelle. Im Ordner Buendel überstehen sie das. */
function Keep() {
  const keeps = useAndroid(() => window.BuendelAndroid?.keepsModels?.() ?? "never");
  if (keeps === "never") return null;
  return (
    <section>
      <div className="line">
        <p>
          Modelle auch nach einer Neuinstallation behalten
          <span className="hint">
            {keeps === "yes"
              ? "An. Sie liegen im Ordner Buendel auf diesem Handy. Löschst du die App, bleiben sie dort und werden wiedergefunden."
              : "Aus. Löschst du die App, sind auch die Modelle weg. Schalte dafür „Zugriff auf alle Dateien“ ein. Hattest du das schon einmal an, findet Bündel deine Modelle so wieder."}
          </span>
        </p>
        {keeps === "no" && <button type="button" className="button plain" onClick={() => window.BuendelAndroid!.askKeepModels()}>Einschalten</button>}
      </div>
    </section>
  );
}

function ModelRow({ model, started }: { model: Model; started: () => void }) {
  const { state } = useApp();
  const [open, setOpen] = useState(false);
  const running = state.session?.modelId === model.id && state.session.phase !== "FAILED";
  const phones = 1 + state.peers.filter((peer) => peer.online && peer.compatible).length;
  const fits = describeFit(model, phones);
  // Unter Windows belegen andere Programme oft viel. Dann lagert der PC aus, und alles wird zäh.
  const crowded = state.self.kind === "pc" && (model.installed || model.recommended) && model.alone && !running && model.bytes > state.self.ramFree;
  const run = (mode?: Mode, even?: boolean) => async () => {
    await send("POST", "run", { modelId: model.id, mode, even });
    started();
  };
  const load = model.download;
  const begun = !load && model.partial > 0;
  const owners = model.installed || load ? [] : state.peers.filter((peer) => peer.online && peer.info?.models.includes(model.id)).map((peer) => peer.name);

  return (
    <li className="model" data-fit={model.fit} data-best={model.recommended}>
      <button type="button" className="model-text" onClick={() => setOpen(true)}>
        <strong>{model.name}</strong>
        <span>{model.recommended ? "Das stärkste für dein Bündel. " : ""}{model.note}</span>
        <span className="fit">{fits}</span>
        {owners.length > 0 && <span>Liegt schon auf {list(owners)} und wird von dort kopiert.</span>}
        {crowded && <span>Gerade sind nur {size(state.self.ramFree)} Arbeitsspeicher frei. Schließ vorher andere Programme.</span>}
      </button>
      <div className="model-side">
        {running ? (
          <span className="live">Läuft</span>
        ) : load && load.phase !== "failed" && !model.installed ? (
          <Action kind="quiet" run={() => send("POST", `models/${model.id}/pause`)}>Anhalten</Action>
        ) : model.installed ? (
          <Action kind={model.recommended ? "main" : "plain"} disabled={model.fit === "NO"} run={run()}>Starten</Action>
        ) : (
          <Action kind={model.recommended ? "main" : "plain"} disabled={model.fit === "NO"} run={() => send("POST", `models/${model.id}/load`)}>
            {load?.phase === "failed" || begun ? "Weiter laden" : "Laden"}
          </Action>
        )}
        <small>{size(model.bytes)}</small>
      </div>
      {begun && (
        <div className="model-load">
          <Bar value={model.partial / model.bytes} />
          <small>{size(model.partial)} von {size(model.bytes)} sind schon da.</small>
        </div>
      )}
      {load && (
        <div className="model-load">
          {load.phase === "failed" ? (
            <p className="problem">{load.error}</p>
          ) : (
            <>
              <Bar value={load.done / load.total} />
              <small>{load.phase === "checking" ? "Datei wird geprüft" : load.phase === "moving" ? "Kommt in den Ordner Buendel" : describe(load.done, load.total, load.perSecond, load.from)}</small>
            </>
          )}
        </div>
      )}
      {open && <Details model={model} fits={fits} phones={phones} running={running} run={run} onClose={() => setOpen(false)} />}
    </li>
  );
}

function describeFit(model: Model, phones: number) {
  if (model.fit === "NO") return `Es fehlen ${size(model.missing)} Arbeitsspeicher.`;
  if (!model.alone) return "Wird auf mehrere Geräte verteilt.";
  if (phones === 1) return "Passt auf dieses Gerät.";
  if (model.solo < 2) return "Passt auf dieses Gerät allein.";
  return model.solo === phones ? `Passt auf jedes Gerät. ${phones} denken gemeinsam nach.` : `Passt auf ${model.solo} von ${phones} Geräten. Die denken gemeinsam nach.`;
}

export function describe(done: number, total: number, perSecond: number, from: string) {
  if (perSecond <= 0) return `${size(done)} von ${size(total)}`;
  const minutes = Math.ceil((total - done) / perSecond / 60);
  const source = from && from !== "Internet" ? ` von ${from}` : "";
  return `${size(done)} von ${size(total)}${source}, noch ${minutes < 2 ? "etwa eine Minute" : `${minutes} Minuten`}`;
}

type DetailsProps = { model: Model; fits: string; phones: number; running: boolean; run: (mode?: Mode, even?: boolean) => () => Promise<void>; onClose: () => void };

function Details({ model, fits, phones, running, run, onClose }: DetailsProps) {
  const { state } = useApp();
  const [deleting, setDeleting] = useState(false);
  const choice = model.installed && !running && phones > 1 && model.alone;
  return (
    <Sheet title={model.name} onClose={onClose}>
      <p>{model.note}</p>
      <dl className="facts">
        <dt>Hersteller</dt><dd>{model.maker}</dd>
        <dt>Parameter</dt><dd>{model.params}</dd>
        <dt>Größe</dt><dd>{size(model.bytes)}</dd>
        <dt>In deinem Bündel</dt><dd>{fits}</dd>
      </dl>
      {choice && (
        <div className="choices">
          <Action run={async () => { await run("TEAM")(); onClose(); }}>{model.solo > 1 ? "Als Team starten" : "Allein starten"}</Action>
          <p className="hint">
            {model.solo > 1
              ? "Jedes Gerät schreibt einen eigenen Entwurf, eines macht daraus die Antwort. Gründlicher, dauert aber länger."
              : "Nur dieses Gerät rechnet. Das ist am schnellsten."}
          </p>
          <Action run={async () => { await run("SPLIT", true)(); onClose(); }}>Verteilt starten</Action>
          <p className="hint">Ein Modell liegt auf allen Geräten zusammen und braucht auf jedem weniger Speicher.</p>
        </div>
      )}
      {model.installed && state.local && !running && (
        <div className="buttons">
          <button type="button" className="button danger" onClick={() => setDeleting(true)}>Von diesem Gerät löschen</button>
        </div>
      )}
      {deleting && (
        <Confirm
          title={`${model.name} löschen?`}
          text={`Das macht ${size(model.bytes)} frei. Um es wieder zu benutzen, musst du es neu laden.`}
          action="Löschen"
          run={async () => { await send("DELETE", `models/${model.id}`); onClose(); }}
          onClose={() => setDeleting(false)}
        />
      )}
    </Sheet>
  );
}
