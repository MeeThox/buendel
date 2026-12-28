import MarkdownIt from "markdown-it";
import { ArrowUp, Brain, History, Image, Square, SquarePen, Trash2 } from "lucide-react";
import { memo, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { ask, number, paint, paints, send, upload, type Member, type Message, type Shape } from "./api";
import { PictureGate, PictureView, SampleButton, SampleChip, SampleView, ShapeButton, type Painting } from "./pictures";
import { shade } from "./sheaf";
import { Sheet, useApp } from "./ui";

type Draft = { id: string; name: string; text: string; done: boolean; lost: boolean };
type Turn = Message & { drafts?: Draft[]; thought?: string; stats?: string; problem?: string; stopped?: boolean; painting?: Painting };
type Talk = { id: string; title: string; at: number; turns: Turn[] };

const STORE = "gespraeche";

function stored(): Talk[] {
  try {
    return JSON.parse(localStorage.getItem(STORE) ?? "[]");
  } catch {
    return [];
  }
}

/** Mit einem Gespräch verschwinden auch seine Bilder. */
function forget(talks: Talk[]) {
  const ids = talks.flatMap((talk) => talk.turns.flatMap(({ painting }) => [painting?.id, painting?.sample])).filter((id) => id !== undefined);
  for (const id of new Set(ids)) void send("DELETE", `pictures/${id}`).catch(() => {});
}

function keep(talks: Talk[]) {
  try {
    localStorage.setItem(STORE, JSON.stringify(talks));
  } catch {
    // Der Speicher des Browsers ist voll. Dann fallen die ältesten Gespräche weg.
    if (talks.length < 2) return;
    const half = Math.floor(talks.length / 2);
    forget(talks.slice(half));
    keep(talks.slice(0, half));
  }
}

const fresh = (): Talk => ({ id: crypto.getRandomValues(new Uint32Array(2)).join(""), title: "", at: Date.now(), turns: [] });

const withLast = (talk: Talk, edit: (turn: Turn) => Turn): Talk => ({ ...talk, turns: talk.turns.map((turn, i) => (i === talk.turns.length - 1 ? edit(turn) : turn)) });
const halted = (turn: Turn): Turn => ({ ...turn, stopped: !turn.content && !turn.painting?.id });

export type Chat = ReturnType<typeof useChat>;

/** Lebt über den Bildschirmen, damit eine Antwort weiterläuft, während man woanders nachsieht. */
export function useChat() {
  const [talks, setTalks] = useState(stored);
  const [talk, setTalk] = useState<Talk>(() => stored()[0] ?? fresh());
  const [working, setWorking] = useState(false);
  const [think, setThink] = useState(false);
  /** Gesetzt, wenn die nächste Eingabe ein Bild werden soll. */
  const [shape, setShape] = useState<Shape>();
  const [sample, setSample] = useState<Blob>();
  const abort = useRef<AbortController>(undefined);

  useEffect(() => {
    if (working || talk.turns.length === 0) return;
    const next = [talk, ...talks.filter((other) => other.id !== talk.id)].sort((a, b) => b.at - a.at);
    forget(next.slice(60));
    keep(next.slice(0, 60));
    setTalks(next.slice(0, 60));
    // Nur ein geändertes Gespräch wird gespeichert, nicht die geänderte Liste.
  }, [talk, working]);

  const stop = useCallback(() => abort.current?.abort(), []);

  /** Hängt eine Frage an und füllt die Antwort darunter, während sie entsteht. */
  const add = useCallback(
    async (question: string, painting: Painting | undefined, work: (change: (edit: (turn: Turn) => Turn) => void, signal: AbortSignal) => Promise<void>) => {
      const control = new AbortController();
      abort.current = control;
      setWorking(true);
      const change = (edit: (turn: Turn) => Turn) => setTalk((now) => (now.id === talk.id ? withLast(now, edit) : now));
      setTalk((now) => ({
        ...now,
        at: Date.now(),
        title: now.title || question.slice(0, 60),
        turns: [...now.turns, { role: "user", content: question, painting }, { role: "assistant", content: "", painting }],
      }));
      try {
        await work(change, control.signal);
      } catch (error) {
        change((turn) => (control.signal.aborted ? halted(turn) : { ...turn, problem: (error as Error).message }));
      }
      if (abort.current === control) setWorking(false);
    },
    [talk.id],
  );

  const draw = useCallback(
    (prompt: string, shape: Shape, sample?: Blob | string) => {
      setSample(undefined);
      return add(prompt, { shape }, async (change, signal) => {
        const id = sample instanceof Blob ? await upload(sample) : sample;
        change((turn) => ({ ...turn, painting: { shape, sample: id } }));
        await paint(
          prompt,
          shape,
          id,
          ({ type, text, progress, picture, device, seconds }) =>
            change((turn) =>
              type === "error" ? { ...turn, problem: text } : { ...turn, painting: { shape, sample: id, id: picture, step: text, progress, device, seconds } },
            ),
          signal,
        );
      });
    },
    [add],
  );
  const alter = useCallback((shape: Shape, sample: Blob) => {
    setShape(shape);
    setSample(sample);
  }, []);

  const say = useCallback(
    (question: string) => {
      // Das Sprachmodell sieht keine Bilder. Ihre Beschreibungen würden es nur verwirren.
      const history = talk.turns.filter((turn) => turn.content && !turn.painting).map(({ role, content }) => ({ role, content }));
      return add(question, undefined, (change, signal) =>
        ask(
          [...history, { role: "user", content: question }],
          think,
          (event) =>
            change((turn) => {
              const drafts = (edit: (draft: Draft) => Draft) => turn.drafts?.map((d) => (d.id === event.member ? edit(d) : d));
              switch (event.type) {
                case "members":
                  return { ...turn, drafts: teamDrafts(event.members ?? []) };
                case "draft":
                  return { ...turn, drafts: drafts((d) => ({ ...d, text: d.text + event.text })) };
                case "draft-done":
                  return { ...turn, drafts: drafts((d) => ({ ...d, done: true, lost: event.text !== undefined })) };
                case "thought":
                  return { ...turn, thought: (turn.thought ?? "") + event.text };
                case "text":
                  return { ...turn, content: turn.content + event.text };
                case "done":
                  return { ...turn, stats: event.perSecond ? `${number(event.perSecond)} Token pro Sekunde` : undefined };
                case "error":
                  return { ...turn, problem: event.text };
              }
            }),
          signal,
        ),
      );
    },
    [add, talk.turns, think],
  );

  const show = useCallback(
    (next: Talk) => {
      if (next.id === talk.id) return;
      if (working) {
        abort.current?.abort();
        const all = [withLast(talk, halted), ...talks.filter((other) => other.id !== talk.id)];
        keep(all);
        setTalks(all);
      }
      setTalk(next);
    },
    [talk, talks, working],
  );
  const begin = useCallback(() => show(fresh()), [show]);
  const remove = useCallback(
    (id: string) => {
      const next = talks.filter((other) => other.id !== id);
      forget(talks.filter((other) => other.id === id));
      keep(next);
      setTalks(next);
      if (id === talk.id) show(fresh());
    },
    [talks, talk.id, show],
  );

  return { talks, talk, working, think, setThink, shape, setShape, sample, setSample, say, draw, alter, stop, show, begin, remove };
}

/** Nur im Team gibt es Entwürfe. */
const teamDrafts = (members: Member[]): Draft[] | undefined =>
  members.length > 1 && members.every((m) => m.until === 0)
    ? members.map((m) => ({ id: m.id, name: m.name, text: "", done: false, lost: false }))
    : undefined;

export function TalkList({ chat, onPick }: { chat: Chat; onPick?: () => void }) {
  if (chat.talks.length === 0) return <p className="hint">Hier stehen später deine Gespräche.</p>;
  return (
    <ul className="talks">
      {chat.talks.map((talk) => (
        <li key={talk.id} data-current={talk.id === chat.talk.id}>
          <button type="button" onClick={() => { chat.show(talk); onPick?.(); }}>{talk.title}</button>
          <button type="button" className="icon-button" aria-label={`„${talk.title}“ löschen`} onClick={() => chat.remove(talk.id)}>
            <Trash2 />
          </button>
        </li>
      ))}
    </ul>
  );
}

export function ChatScreen({ chat, goToModels }: { chat: Chat; goToModels: () => void }) {
  const { state } = useApp();
  const [listing, setListing] = useState(false);
  const list = useRef<HTMLDivElement>(null);
  const stick = useRef(true);
  const session = state.session;
  const ready = session?.phase === "READY";
  const model = state.models.find((m) => m.id === session?.modelId);
  const { turns } = chat.talk;
  // Für ein Bild macht das Sprachmodell Platz und startet danach von selbst wieder.
  const resting = session?.phase === "STARTING" && (state.studio.places.some((place) => place.info.busy) || (chat.working && turns.at(-1)?.painting !== undefined));

  useLayoutEffect(() => {
    if (stick.current && list.current) list.current.scrollTop = list.current.scrollHeight;
  }, [turns]);

  const phones = session?.members.filter((m) => m.phase === "READY").length ?? 0;
  return (
    <main className="chat">
      <header className="chat-head">
        <button type="button" className="icon-button narrow-only" aria-label="Gespräche" onClick={() => setListing(true)}><History /></button>
        <p>
          <strong>{ready ? model?.name : session?.phase === "STARTING" ? `${model?.name} ${resting ? "macht Pause" : "startet"}` : "Kein Modell aktiv"}</strong>
          {ready && <span>{phones > 1 ? `auf ${phones} Geräten` : "auf einem Gerät"}</span>}
        </p>
        <button type="button" className="icon-button" aria-label="Neues Gespräch" onClick={chat.begin}><SquarePen /></button>
      </header>
      <div
        className="turns"
        ref={list}
        onScroll={(event) => {
          const box = event.currentTarget;
          stick.current = box.scrollHeight - box.scrollTop - box.clientHeight < 60;
        }}
      >
        {turns.length === 0 ? (
          <Empty chat={chat} ready={ready} starting={session?.phase === "STARTING"} goToModels={goToModels} />
        ) : (
          turns.map((turn, i) => (
            <TurnView
              key={i}
              turn={turn}
              prompt={turns[i - 1]?.content ?? ""}
              sample={turn.role === "user" ? turns[i + 1]?.painting?.sample : undefined}
              live={chat.working && i === turns.length - 1}
              draw={chat.working || !paints(state.studio) ? undefined : chat.draw}
              alter={chat.working || !paints(state.studio) ? undefined : chat.alter}
            />
          ))
        )}
      </div>
      {chat.shape && !paints(state.studio) && <PictureGate studio={state.studio} />}
      <Composer chat={chat} ready={ready} starting={session?.phase === "STARTING"} onSend={() => { stick.current = true; }} />
      {listing && <Sheet title="Gespräche" onClose={() => setListing(false)}><TalkList chat={chat} onPick={() => setListing(false)} /></Sheet>}
    </main>
  );
}

const IDEAS = [
  "Erklär mir einfach, wie ein Sprachmodell funktioniert.",
  "Schreib eine freundliche Absage für eine Einladung am Samstag.",
  "Was koche ich aus Kartoffeln, Eiern und Spinat?",
];

const PICTURE_IDEAS = [
  "Ein kleines Holzhaus am Bergsee im Morgennebel, Foto",
  "Eine rote Katze liest Zeitung in einem Café, Aquarell",
  "Ein Leuchtturm im Sturm bei Nacht, dramatisches Licht",
];

function Empty({ chat, ready, starting, goToModels }: { chat: Chat; ready: boolean; starting: boolean; goToModels: () => void }) {
  const { state } = useApp();
  const { shape } = chat;
  if (shape) {
    return (
      <div className="empty">
        <h1>Was soll auf dem Bild sein?</h1>
        <p>Beschreibe Motiv, Umgebung, Licht und Stil. Mit einer Vorlage zeigst du, wie es aussehen soll.</p>
        {paints(state.studio) && (
          <ul className="ideas">
            {PICTURE_IDEAS.map((idea) => <li key={idea}><button type="button" onClick={() => chat.draw(idea, shape)}>{idea}</button></li>)}
          </ul>
        )}
      </div>
    );
  }
  if (!ready) {
    return (
      <div className="empty">
        <h1>{starting ? "Das Modell startet gerade" : "Starte zuerst ein Modell"}</h1>
        <p>{starting ? "Sobald es bereit ist, kannst du hier fragen." : "Danach läuft alles auf deinen Geräten, auch ohne Internet."}</p>
        {!starting && <button type="button" className="button main" onClick={goToModels}>Modell wählen</button>}
      </div>
    );
  }
  return (
    <div className="empty">
      <h1>Was möchtest du wissen?</h1>
      <ul className="ideas">
        {IDEAS.map((idea) => <li key={idea}><button type="button" onClick={() => chat.say(idea)}>{idea}</button></li>)}
      </ul>
    </div>
  );
}

type TurnProps = { turn: Turn; prompt: string; sample?: string; live: boolean; draw?: Chat["draw"]; alter?: Chat["alter"] };

const TurnView = memo(function TurnView({ turn, prompt, sample, live, draw, alter }: TurnProps) {
  if (turn.role === "user") return <div className="turn user">{sample && <SampleView id={sample} />}{turn.content}</div>;
  const { painting } = turn;
  if (painting) {
    return (
      <div className="turn assistant">
        {!turn.problem && (
          <PictureView
            painting={painting}
            prompt={prompt}
            live={live}
            again={draw && (() => draw(prompt, painting.shape, painting.sample))}
            change={alter && ((data) => alter(painting.shape, data))}
          />
        )}
        {turn.problem && <p className="problem">{turn.problem}</p>}
        {turn.stopped && <p className="waiting">Angehalten</p>}
      </div>
    );
  }
  const drafting = live && !turn.content && turn.drafts;
  return (
    <div className="turn assistant" aria-live={live ? "polite" : undefined}>
      {turn.drafts && <Drafts drafts={turn.drafts} live={Boolean(drafting)} />}
      {turn.thought && (
        <details className="thought" open={live && !turn.content}>
          <summary>{live && !turn.content ? "Denkt nach" : "Gedankengang"}</summary>
          <p>{turn.thought}</p>
        </details>
      )}
      {turn.content && <Markdown text={turn.content} />}
      {live && !turn.content && !turn.thought && !turn.drafts && <p className="waiting">Liest die Frage</p>}
      {turn.problem && <p className="problem">{turn.problem}</p>}
      {turn.stopped && <p className="waiting">Angehalten</p>}
      {turn.stats && !live && <p className="stats">{turn.stats}</p>}
    </div>
  );
});

function Drafts({ drafts, live }: { drafts: Draft[]; live: boolean }) {
  const finished = drafts.every((draft) => draft.done);
  if (!live) {
    return (
      <details className="drafts-done">
        <summary>{drafts.filter((d) => !d.lost && d.text).length} Entwürfe ansehen</summary>
        {drafts.map((draft) => (
          <section key={draft.id}>
            <h3>{draft.name}{draft.lost && ", ausgefallen"}</h3>
            {draft.text && <Markdown text={draft.text} />}
          </section>
        ))}
      </details>
    );
  }
  return (
    <div className="drafts">
      <p>{finished ? "Entwürfe werden zusammengefasst" : "Alle Geräte schreiben einen Entwurf"}</p>
      {drafts.map((draft, i) => (
        <div key={draft.id} className="draft" data-done={draft.done}>
          <span className="swatch" style={{ background: shade(i) }} />
          <strong>{draft.name}</strong>
          <span>{draft.lost ? "Ausgefallen, geht ohne" : draft.text.slice(-160) || "Liest die Frage"}</span>
        </div>
      ))}
    </div>
  );
}

// html ist aus: Was das Modell schreibt, wird nie als Code ausgeführt.
const markdown = new MarkdownIt({ html: false, linkify: true, breaks: true });

function Markdown({ text }: { text: string }) {
  const html = useMemo(() => markdown.render(text), [text]);
  return <div className="prose" dangerouslySetInnerHTML={{ __html: html }} />;
}

function Composer({ chat, ready, starting, onSend }: { chat: Chat; ready: boolean; starting: boolean; onSend: () => void }) {
  const [text, setText] = useState("");
  const field = useRef<HTMLTextAreaElement>(null);
  const { state } = useApp();
  const { shape } = chat;
  const can = (shape ? paints(state.studio) : ready) && !chat.working && text.trim().length > 0;

  useLayoutEffect(() => {
    const box = field.current!;
    box.style.height = "auto";
    box.style.height = `${Math.min(box.scrollHeight, 180)}px`;
  }, [text]);

  const submit = () => {
    if (!can) return;
    onSend();
    void (shape ? chat.draw(text.trim(), shape, chat.sample) : chat.say(text.trim()));
    setText("");
  };
  return (
    <form className="composer" onSubmit={(event) => { event.preventDefault(); submit(); }}>
      {shape && chat.sample && <SampleChip data={chat.sample} onRemove={() => chat.setSample(undefined)} />}
      <textarea
        ref={field}
        rows={1}
        value={text}
        placeholder={shape ? (chat.sample ? "Was soll daraus werden?" : "Beschreibe dein Bild") : ready ? "Frag dein Bündel" : starting ? "Das Modell startet noch" : "Es läuft noch kein Modell"}
        aria-label={shape ? "Beschreibung des Bildes" : "Deine Frage"}
        onChange={(event) => setText(event.target.value)}
        onKeyDown={(event) => {
          // Am PC schickt Enter ab. Auf dem Handy macht die Taste eine neue Zeile.
          if (event.key === "Enter" && !event.shiftKey && !event.nativeEvent.isComposing && matchMedia("(hover: hover)").matches) {
            event.preventDefault();
            submit();
          }
        }}
      />
      <div className="toggles">
        <button type="button" className="toggle" aria-pressed={shape !== undefined} onClick={() => chat.setShape(shape ? undefined : "SQUARE")}>
          <Image /> Bild
        </button>
        {shape && <SampleButton onPick={(data, shape) => { chat.alter(shape, data); field.current?.focus(); }} />}
        {shape ? (
          <ShapeButton shape={shape} onChange={chat.setShape} />
        ) : (
          <button type="button" className="toggle" aria-pressed={chat.think} onClick={() => chat.setThink(!chat.think)}>
            <Brain /> Gründlich
          </button>
        )}
      </div>
      {chat.working ? (
        <button type="button" className="send" aria-label="Antwort anhalten" onClick={chat.stop}><Square /></button>
      ) : (
        <button type="submit" className="send" aria-label="Abschicken" disabled={!can}><ArrowUp /></button>
      )}
    </form>
  );
}
