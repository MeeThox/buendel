import { useCallback, useEffect, useState } from "react";

export type Phase = "STARTING" | "READY" | "FAILED";
export type Mode = "TEAM" | "SPLIT";
export type Fit = "TEAM" | "SPLIT" | "NO";

export type Download = {
  modelId: string;
  done: number;
  total: number;
  perSecond: number;
  phase: "loading" | "checking" | "moving" | "failed";
  from: string;
  error?: string;
};

export type Member = {
  id: string;
  name: string;
  phase: Phase;
  step: string;
  from: number;
  until: number;
  bytes: number;
  loaded: number;
  /** So viel davon liegt auf der Grafikkarte. */
  card: number;
};

export type Session = {
  id: string;
  chief: string;
  mode: Mode;
  modelId: string;
  phase: Phase;
  step: string;
  progress?: number;
  layers: number;
  /** So viele Token überblickt das Modell auf einmal. */
  context: number;
  members: Member[];
  even: boolean;
  spare: string[];
  error?: string;
};

export type Phone = {
  id: string;
  name: string;
  chip: string;
  kind: "phone" | "pc";
  ramTotal: number;
  ramFree: number;
  budget: number;
  diskFree: number;
  /** In Prozent. Kleiner als null heißt: hat keinen Akku. */
  battery: number;
  charging: boolean;
  thermal: number;
  models: string[];
  downloads: Download[];
  /** Die Grafikkarte und der Speicher, den sie dazugibt. */
  card?: { name: string; room: number };
};

export type Peer = { id: string; name: string; address: string; online: boolean; compatible: boolean; info?: Phone };

export type Model = {
  id: string;
  name: string;
  maker: string;
  params: string;
  bytes: number;
  note: string;
  installed: boolean;
  fit: Fit;
  /** Passt auf dieses Gerät allein. */
  alone: boolean;
  /** Auf so viele Geräte passt es jeweils ganz. */
  solo: number;
  missing: number;
  recommended: boolean;
  download?: Download;
  /** So viele Bytes liegen von einem unterbrochenen Download schon hier. */
  partial: number;
};

export type Shape = "SQUARE" | "PORTRAIT" | "LANDSCAPE";

/** Was dieses Bündel für Bilder hat. */
export type Studio = {
  name: string;
  maker: string;
  note: string;
  bytes: number;
  /** Alle Geräte, die Bilder rechnen können. Das erste rechnet. */
  places: StudioPlace[];
};

export type StudioPlace = {
  id: string;
  device: string;
  kind: "phone" | "pc";
  /** Wahr, wenn es dieses Gerät selbst ist. */
  here: boolean;
  info: { installed: boolean; busy: boolean; partial: number; download?: Download };
};

/** Wahr, wenn ein Gerät da ist, das sofort malen kann. */
export const paints = (studio: Studio) => studio.places[0]?.info.installed === true;

export type PaintEvent = {
  type: "step" | "picture" | "error";
  text?: string;
  progress?: number;
  picture?: string;
  device?: string;
  seconds?: number;
};

/** So viel Speicher gibt ein Gerät für Modelle her. */
export const room = (phone: Phone) => phone.budget + (phone.card?.room ?? 0);

export type Update = {
  /** Die Fassung, die gerade läuft. */
  current: string;
  /** Eine neuere, falls es eine gibt. */
  version?: string;
  bytes: number;
  phase: "idle" | "loading" | "ready";
  progress?: number;
  /** Millisekunden seit 1970, 0 heißt noch nie. */
  checked: number;
  error?: string;
};

export type State = {
  self: Phone;
  /** Falsch, wenn die Oberfläche in einem Browser läuft und nicht in der App. */
  local: boolean;
  code?: string;
  address?: string;
  peers: Peer[];
  nearby: string[];
  session?: Session;
  models: Model[];
  studio: Studio;
  pc?: { enabled: boolean; pin: string; apiKey: string };
  card?: { name: string; enabled: boolean };
  /** Nur in der App auf dem Handy. */
  update?: Update;
  share: number;
  cacheBytes: number;
};

export type Message = { role: "user" | "assistant"; content: string };

export type ChatEvent = {
  type: "members" | "draft" | "draft-done" | "thought" | "text" | "done" | "error";
  text?: string;
  member?: string;
  members?: Member[];
  tokens?: number;
  perSecond?: number;
};

export class ApiError extends Error {
  constructor(
    readonly status: number,
    message: string,
  ) {
    super(message);
  }
}

const handed = new URLSearchParams(location.hash.slice(1)).get("t");
if (handed) {
  sessionStorage.setItem("token", handed);
  history.replaceState(null, "", location.pathname);
}
let token = sessionStorage.getItem("token") ?? localStorage.getItem("token") ?? "";

async function request(method: string, path: string, body?: unknown, signal?: AbortSignal): Promise<Response> {
  let response: Response;
  try {
    response = await fetch(`/api/${path}`, {
      method,
      signal,
      headers: { Authorization: `Bearer ${token}` },
      body: body === undefined || typeof body === "string" ? body : JSON.stringify(body),
    });
  } catch (error) {
    if (signal?.aborted) throw error;
    throw new ApiError(0, "Bündel antwortet nicht. Ist die App noch offen?");
  }
  if (response.ok) return response;
  const reason = await response.json().catch(() => null);
  throw new ApiError(response.status, reason?.error ?? `Fehler ${response.status}`);
}

export async function login(pin: string): Promise<void> {
  const answer = await (await request("POST", "login", { pin })).json();
  token = answer.token;
  localStorage.setItem("token", token);
}

export const send = async (method: "POST" | "DELETE", path: string, body?: unknown): Promise<void> => {
  await request(method, path, body);
};

export const ask = (messages: Message[], think: boolean, onEvent: (event: ChatEvent) => void, signal: AbortSignal) =>
  follow("ask", { messages, think }, onEvent, signal);

/** `sample` ist der Name einer Vorlage, die schon hochgeladen ist. */
export const paint = (prompt: string, shape: Shape, sample: string | undefined, onEvent: (event: PaintEvent) => void, signal: AbortSignal) =>
  follow("paint", { prompt, shape, sample }, onEvent, signal);

export async function upload(data: Blob): Promise<string> {
  const address = await new Promise<string>((done, fail) => {
    const reader = new FileReader();
    reader.onload = () => done(reader.result as string);
    reader.onerror = () => fail(new Error("Die Vorlage lässt sich nicht lesen."));
    reader.readAsDataURL(data);
  });
  return (await (await request("POST", "pictures", address.slice(address.indexOf(",") + 1))).json()).id;
}

export const picture = async (id: string): Promise<Blob> => (await request("GET", `pictures/${id}`)).blob();

/** Schickt eine Anfrage und reicht jedes Ereignis weiter, sobald es da ist. */
async function follow<T>(path: string, body: unknown, onEvent: (event: T) => void, signal: AbortSignal) {
  const response = await request("POST", path, body, signal);
  const reader = response.body!.pipeThrough(new TextDecoderStream()).getReader();
  let rest = "";
  for (;;) {
    const { done, value } = await reader.read();
    if (done) return;
    const lines = (rest + value).split("\n");
    rest = lines.pop() ?? "";
    for (const line of lines) if (line.startsWith("data: ")) onEvent(JSON.parse(line.slice(6)));
  }
}

export type Live = { state?: State; problem?: ApiError; refresh: () => Promise<void> };

/** Fragt die App jede Sekunde nach dem Stand, solange die Seite sichtbar ist. */
export function useLive(): Live {
  const [state, setState] = useState<State>();
  const [problem, setProblem] = useState<ApiError>();

  const refresh = useCallback(async () => {
    try {
      setState(await (await request("GET", "state")).json());
      setProblem(undefined);
    } catch (error) {
      setProblem(error as ApiError);
    }
  }, []);

  useEffect(() => {
    let timer = 0;
    let stopped = false;
    const loop = async () => {
      if (!document.hidden) await refresh();
      if (!stopped) timer = window.setTimeout(loop, 1000);
    };
    void loop();
    return () => {
      stopped = true;
      window.clearTimeout(timer);
    };
  }, [refresh]);

  return { state, problem, refresh };
}

type AndroidBridge = {
  unrestricted(): boolean;
  askUnrestricted(): void;
  keepsModels(): "yes" | "no" | "never";
  askKeepModels(): void;
  savePicture(id: string, name: string): boolean;
};

/** Das Fenster von Buendel.exe. Nur dort gibt es window.chrome.webview. */
type WindowsHost = {
  postMessage(wish: { do: "stand" | "firewall" }): void;
  addEventListener(type: "message", listen: (event: MessageEvent<{ firewall: boolean }>) => void): void;
  removeEventListener(type: "message", listen: (event: MessageEvent<{ firewall: boolean }>) => void): void;
};

declare global {
  interface Window {
    BuendelAndroid?: AndroidBridge;
    chrome?: { webview?: WindowsHost };
    /** Die Zurück-Taste des Handys. Gibt true zurück, wenn hier etwas zu schließen war. */
    buendelBack?: () => boolean;
  }
}

const decimal = new Intl.NumberFormat("de-DE", { maximumFractionDigits: 1 });
export const number = (value: number) => decimal.format(value);
export const list = (names: string[]) => new Intl.ListFormat("de-DE").format(names);
export const size = (bytes: number) => (bytes >= 1e9 ? `${number(bytes / 1e9)} GB` : `${Math.round(bytes / 1e6)} MB`);
