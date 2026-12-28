import { send, size } from "./api";
import { Action, Bar, useApp } from "./ui";

/** Erscheint, sobald es eine neuere Fassung der App gibt, und führt bis zur Installation. */
export function UpdateNotice() {
  const { state } = useApp();
  const update = state.update;
  if (!update?.version) return null;
  const loading = update.phase === "loading";
  const ready = update.phase === "ready";
  return (
    <section className="running" aria-label="Update">
      <h2>Bündel {update.version} ist da</h2>
      {loading ? (
        <>
          <p>Wird geladen{update.progress !== undefined && `, ${Math.round(update.progress * 100)} %`}</p>
          <Bar value={update.progress} />
        </>
      ) : (
        <>
          <p>
            {ready
              ? "Das Update ist geladen. Fragt Android nach der Erlaubnis, Apps aus Bündel zu installieren, schalte sie ein."
              : `Du hast Version ${update.current}. Das Update ist ${size(update.bytes)} groß, dein Bündel und deine Modelle bleiben.`}
            {state.session && " Beim Installieren endet, was hier gerade rechnet."}
            {state.self.downloads.some((load) => load.phase === "loading") && " Der laufende Download hält an und geht danach dort weiter."}
          </p>
          {update.error && <p className="problem">{update.error}</p>}
          <div className="buttons">
            <Action kind="main" run={() => send("POST", "update")}>{ready ? "Installieren" : "Aktualisieren"}</Action>
          </div>
        </>
      )}
    </section>
  );
}

/** In den Einstellungen: welche Fassung läuft, und von Hand nachsehen. */
export function UpdateSettings() {
  const { state } = useApp();
  const update = state.update;
  if (!update) return null;
  const time = new Date(update.checked).toLocaleString("de-DE", { day: "numeric", month: "long", hour: "2-digit", minute: "2-digit" });
  return (
    <section>
      <h2>Updates</h2>
      <div className="line">
        <p>
          Version {update.current}
          <span className="hint">
            {update.checked === 0 ? "Noch nicht nachgesehen, ob es eine neuere gibt." : `${update.version ? `${update.version} ist da` : "Das ist die neueste"}. Zuletzt nachgesehen am ${time}.`}
          </span>
        </p>
        <Action busyText="Sieht nach" run={() => send("POST", "update/look")}>Nachsehen</Action>
      </div>
      <UpdateNotice />
    </section>
  );
}
