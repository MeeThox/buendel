import { Camera, Download, ImagePlus, Images, Pencil, RectangleHorizontal, RectangleVertical, RefreshCw, Square, X } from "lucide-react";
import { useEffect, useRef, useState } from "react";
import { paints, picture, send, size, type Shape, type Studio, type StudioPlace } from "./api";
import { describe } from "./models";
import { Action, Bar, Confirm, Sheet, useApp } from "./ui";

const SHAPES: { id: Shape; label: string; icon: typeof Square; ratio: string }[] = [
  { id: "SQUARE", label: "Quadrat", icon: Square, ratio: "1 / 1" },
  { id: "PORTRAIT", label: "Hoch", icon: RectangleVertical, ratio: "832 / 1216" },
  { id: "LANDSCAPE", label: "Quer", icon: RectangleHorizontal, ratio: "1216 / 832" },
];
const ratio = (shape: Shape) => SHAPES.find((each) => each.id === shape)!.ratio;

export type Painting = { shape: Shape; /** Die Vorlage, nach der sich das Bild richtet. */ sample?: string; id?: string; step?: string; progress?: number; device?: string; seconds?: number };

const loading = ({ info }: StudioPlace) => (info.download && info.download.phase !== "failed" ? info.download : undefined);
const nameOf = (place: StudioPlace) => (!place.here ? place.device : place.kind === "pc" ? "Dieser PC" : "Dieses Handy");

/** Laden, anhalten, weiterladen. */
function LoadButton({ place, main }: { place: StudioPlace; main?: boolean }) {
  const target = { device: place.id };
  if (loading(place)) return <Action kind="quiet" run={() => send("POST", "studio/pause", target)}>Anhalten</Action>;
  return (
    <Action kind={main ? "main" : "plain"} run={() => send("POST", "studio/load", target)}>
      {place.info.partial > 0 || place.info.download ? "Weiter laden" : "Laden"}
    </Action>
  );
}

function LoadState({ place, bytes }: { place: StudioPlace; bytes: number }) {
  const { download, installed, partial } = place.info;
  if (installed) return null;
  const load = loading(place);
  if (download?.phase === "failed") return <p className="problem">{download.error}</p>;
  if (!load && !partial) return null;
  return (
    <div className="model-load">
      <Bar value={(load?.done ?? partial) / bytes} />
      <small>
        {!load ? `${size(partial)} von ${size(bytes)} sind schon da.` : load.phase === "checking" ? "Dateien werden geprüft" : describe(load.done, load.total, load.perSecond, load.from)}
      </small>
    </div>
  );
}

/** Ein Gerät, das Bilder rechnen kann, mit dem, was dort zu tun ist. */
function PlaceRow({ place, main, onDelete }: { place: StudioPlace; main?: boolean; onDelete?: () => void }) {
  const { state } = useApp();
  const { places, bytes } = state.studio;
  const { installed, busy } = place.info;
  const first = places[0]!;
  const hint = !installed
    ? place.kind === "pc" ? "Schnell und in voller Größe." : "Braucht einige Minuten pro Bild und malt halb so groß."
    : place === first ? "Rechnet deine Bilder." : `Springt ein, wenn ${nameOf(first)} nicht da ist.`;
  return (
    <li>
      <div className="line">
        <p>{nameOf(place)}<span className="hint">{hint}</span></p>
        {busy ? <span className="live">Rechnet</span>
          : !installed ? <LoadButton place={place} main={main} />
          : onDelete ? <button type="button" className="button danger" onClick={onDelete}>Löschen</button>
          : <span className="hint">Bereit</span>}
      </div>
      <LoadState place={place} bytes={bytes} />
    </li>
  );
}

/** Steht über dem Eingabefeld, solange etwas fehlt, um Bilder zu rechnen. */
export function PictureGate({ studio }: { studio: Studio }) {
  if (studio.places.length === 0) {
    return (
      <div className="gate">
        <p>Dieses Gerät kann keine Bilder rechnen. Das können PCs und neuere Handys mit 12 GB Arbeitsspeicher. Öffne Bündel dort und verbinde es.</p>
      </div>
    );
  }
  return (
    <div className="gate">
      <p>Für Bilder braucht {studio.places.length > 1 ? "eines dieser Geräte" : "dein Bündel"} einmal das Bildmodell. Es ist {size(studio.bytes)} groß.</p>
      <ul className="places">
        {studio.places.map((place, i) => <PlaceRow key={place.id} place={place} main={i === 0} />)}
      </ul>
    </div>
  );
}

/** Das Bildmodell auf der Seite Modelle. */
export function PictureModel() {
  const { state } = useApp();
  const [deleting, setDeleting] = useState(false);
  const { studio } = state;
  return (
    <section className="picture-model">
      <h2>Bilder</h2>
      <div className="model">
        <div className="model-text">
          <strong>{studio.name}</strong>
          <span>{studio.note}</span>
          {paints(studio) && <span>Schalte im Chat auf „Bild“ und beschreibe, was du sehen willst.</span>}
          {studio.places.length === 0 && <span className="fit">Braucht einen PC oder ein neueres Handy mit 12 GB Arbeitsspeicher.</span>}
        </div>
        <div className="model-side"><small>{size(studio.bytes)}</small></div>
        {studio.places.length > 0 && (
          <ul className="places">
            {studio.places.map((place) => <PlaceRow key={place.id} place={place} onDelete={place.here && state.local ? () => setDeleting(true) : undefined} />)}
          </ul>
        )}
      </div>
      {deleting && (
        <Confirm
          title="Bildmodell löschen?"
          text={`Das macht auf diesem Gerät ${size(studio.bytes)} frei. Deine fertigen Bilder bleiben.`}
          action="Löschen"
          run={() => send("DELETE", "studio")}
          onClose={() => setDeleting(false)}
        />
      )}
    </section>
  );
}

/** Zeigt das Format und schaltet beim Antippen zum nächsten. */
export function ShapeButton({ shape, onChange }: { shape: Shape; onChange: (shape: Shape) => void }) {
  const at = SHAPES.findIndex((each) => each.id === shape);
  const { label, icon: Icon } = SHAPES[at]!;
  return (
    <button type="button" className="toggle" aria-label={`Format: ${label}`} title="Format wechseln" onClick={() => onChange(SHAPES[(at + 1) % SHAPES.length]!.id)}>
      <Icon /> {label}
    </button>
  );
}

/** So groß ist eine Vorlage höchstens. Mehr macht das Bild kaum besser, aber die Grafikkarte viel langsamer. */
const SAMPLE_SIDE = 640;

/** Verkleinert ein Foto. Dabei fallen auch Ort und Kameradaten weg, die im Original stehen. */
async function shrink(data: Blob): Promise<{ data: Blob; shape: Shape }> {
  const image = await createImageBitmap(data).catch(() => {
    throw new Error("Dieses Bild lässt sich nicht öffnen. Nimm ein JPG oder PNG.");
  });
  const scale = Math.min(1, SAMPLE_SIDE / Math.max(image.width, image.height));
  const canvas = document.createElement("canvas");
  canvas.width = Math.max(16, Math.round(image.width * scale));
  canvas.height = Math.max(16, Math.round(image.height * scale));
  const pen = canvas.getContext("2d")!;
  pen.imageSmoothingQuality = "high";
  pen.fillStyle = "#fff";
  pen.fillRect(0, 0, canvas.width, canvas.height);
  pen.drawImage(image, 0, 0, canvas.width, canvas.height);
  image.close();
  const small = await new Promise<Blob | null>((done) => canvas.toBlob(done, "image/png"));
  if (!small) throw new Error("Dieses Bild lässt sich nicht verkleinern.");
  const wide = canvas.width / canvas.height;
  return { data: small, shape: wide > 1.15 ? "LANDSCAPE" : wide < 1 / 1.15 ? "PORTRAIT" : "SQUARE" };
}

/** Holt eine Vorlage: am Handy mit der Kamera oder aus den Fotos, am PC aus einer Datei. */
export function SampleButton({ onPick }: { onPick: (data: Blob, shape: Shape) => void }) {
  const { act } = useApp();
  const [asking, setAsking] = useState(false);
  const file = useRef<HTMLInputElement>(null);
  const camera = useRef<HTMLInputElement>(null);
  const take = (input: HTMLInputElement) => {
    const chosen = input.files?.[0];
    input.value = "";
    setAsking(false);
    if (chosen) void act(async () => { const small = await shrink(chosen); onPick(small.data, small.shape); });
  };
  return (
    <>
      <button type="button" className="toggle" onClick={() => (matchMedia("(pointer: coarse)").matches ? setAsking(true) : file.current!.click())}>
        <ImagePlus /> Vorlage
      </button>
      <input ref={file} type="file" accept="image/*" hidden onChange={(event) => take(event.currentTarget)} />
      <input ref={camera} type="file" accept="image/*" capture="environment" hidden onChange={(event) => take(event.currentTarget)} />
      {asking && (
        <Sheet title="Vorlage" onClose={() => setAsking(false)}>
          <p>Das neue Bild richtet sich nach deinem Foto. Danach schreibst du dazu, was daraus werden soll.</p>
          <div className="buttons stacked">
            <button type="button" className="button main" onClick={() => camera.current!.click()}><Camera /> Foto machen</button>
            <button type="button" className="button plain" onClick={() => file.current!.click()}><Images /> Aus den Fotos wählen</button>
          </div>
        </Sheet>
      )}
    </>
  );
}

/** Die gewählte Vorlage über dem Eingabefeld. */
export function SampleChip({ data, onRemove }: { data: Blob; onRemove: () => void }) {
  const [address, setAddress] = useState<string>();
  useEffect(() => {
    const url = URL.createObjectURL(data);
    setAddress(url);
    return () => URL.revokeObjectURL(url);
  }, [data]);
  return (
    <div className="sample">
      <img src={address} alt="" />
      <p>Vorlage<span className="hint">Das neue Bild richtet sich danach.</span></p>
      <button type="button" className="icon-button" aria-label="Vorlage entfernen" onClick={onRemove}><X /></button>
    </div>
  );
}

/** Ein Bild, das auf diesem Gerät liegt. */
function usePicture(id?: string) {
  const [found, setFound] = useState<{ address?: string; gone?: boolean }>({});
  useEffect(() => {
    if (!id) return;
    let url = "";
    let left = false;
    picture(id).then(
      (data) => {
        if (left) return;
        url = URL.createObjectURL(data);
        setFound({ address: url });
      },
      () => setFound({ gone: true }),
    );
    return () => {
      left = true;
      URL.revokeObjectURL(url);
    };
  }, [id]);
  return found;
}

export function SampleView({ id }: { id: string }) {
  const { address } = usePicture(id);
  return address ? <img className="shown-sample" src={address} alt="Vorlage" /> : null;
}

type PictureProps = { painting: Painting; prompt: string; live: boolean; again?: () => void; change?: (data: Blob) => void };

/** Der Stand, solange gerechnet wird. Auf dem Handy dauert ein Schritt eine Minute oder mehr, die Uhr zeigt, dass es weitergeht. */
function Progress({ painting }: { painting: Painting }) {
  const { state } = useApp();
  const [seconds, setSeconds] = useState(0);
  useEffect(() => {
    const began = Date.now();
    const timer = window.setInterval(() => setSeconds(Math.floor((Date.now() - began) / 1000)), 1000);
    return () => window.clearInterval(timer);
  }, []);
  const place = state.studio.places.find((each) => each.device === painting.device);
  return (
    <div className="canvas" data-shape={painting.shape} style={{ aspectRatio: ratio(painting.shape) }}>
      <p role="status">{painting.step ?? "Auftrag wird geschickt"}</p>
      <Bar value={painting.progress} />
      <small>{Math.floor(seconds / 60)}:{String(seconds % 60).padStart(2, "0")}</small>
      {place?.kind === "phone" && <small>{place.here ? "Dein Handy rechnet selbst." : `${place.device} rechnet.`} Das dauert ein paar Minuten.</small>}
    </div>
  );
}

/** Dauer in Worten, wie man sie liest. */
const lasted = (seconds: number) => (seconds < 100 ? `${seconds} Sekunden` : `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, "0")} Minuten`);

/** Ein Bild im Gespräch: erst der Stand, dann das Bild. */
export function PictureView({ painting, prompt, live, again, change }: PictureProps) {
  const { act, notify } = useApp();
  const { id, shape } = painting;
  const { address, gone } = usePicture(id);

  if (!id) return live ? <Progress painting={painting} /> : null;
  if (gone) return <p className="waiting">Dieses Bild gibt es nicht mehr.</p>;

  const save = () =>
    act(async () => {
      const name = fileName(prompt);
      const phone = window.BuendelAndroid;
      if (phone) {
        if (!phone.savePicture(id, name)) throw new Error("Das Bild ließ sich nicht speichern.");
        notify("In deinen Fotos gespeichert");
        return;
      }
      const link = document.createElement("a");
      link.href = address!;
      link.download = name;
      link.click();
      notify("In deinen Downloads gespeichert");
    });

  return (
    <figure className="picture">
      <div className="canvas" data-shape={shape} style={{ aspectRatio: ratio(shape) }}>{address && <img src={address} alt={prompt} />}</div>
      <figcaption>
        <button type="button" className="button quiet" disabled={!address} onClick={save}><Download /> Speichern</button>
        {again && <button type="button" className="button quiet" onClick={again}><RefreshCw /> Noch einmal</button>}
        {change && <Action kind="quiet" run={async () => change((await shrink(await picture(id))).data)}><Pencil /> Ändern</Action>}
        {painting.seconds !== undefined && <span className="stats">{lasted(painting.seconds)} auf {painting.device}</span>}
      </figcaption>
    </figure>
  );
}

const fileName = (prompt: string) => {
  const words = prompt.replace(/[^\p{L}\p{N} ]+/gu, " ").trim().split(/\s+/).slice(0, 6).join(" ").slice(0, 50).trim();
  return `${words || "Bild"}.png`;
};
