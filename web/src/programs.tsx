import { useState, type ReactNode } from "react";
import { Copy, useApp } from "./ui";

type Door = { base: string; key: string; context: number };
type Program = { name: string; model?: (door: Door) => ReactNode; mcp: (door: Door) => ReactNode };

/** Eintrag für alle Programme, die MCP-Server in einer JSON-Datei führen. */
const entry = ({ base, key }: Door, type?: string) => ({ ...(type && { type }), url: `${base}/mcp`, headers: { Authorization: `Bearer ${key}` } });
const json = (value: unknown) => JSON.stringify(value, null, 2);

const PROGRAMS: Program[] = [
  {
    name: "IntelliJ",
    model: ({ base, key, context }) => (
      <ol>
        <li>Öffne in IntelliJ die Settings und dort Tools, AI Assistant, „Providers & API keys“.</li>
        <li>
          Wähle unter „Third-party AI providers“ den Provider „OpenAI-compatible“ und trage das ein:
          <Values rows={[["URL", `${base}/v1`], ["API Key", key]]} />
        </li>
        <li>Schalte „Tool calling“ ein und drücke „Test Connection“.</li>
        <li>Wähle unter „Model Assignment“ das Modell aus Bündel und trage bei „Context window“ {context} ein.</li>
      </ol>
    ),
    mcp: (door) => (
      <ol>
        <li>Öffne in den Settings Tools, AI Assistant, „Model Context Protocol (MCP)“ und drücke „Add server“.</li>
        <li>Wähle HTTP, füge das ein und bestätige: <Snippet text={json({ mcpServers: { buendel: entry(door) } })} /></li>
      </ol>
    ),
  },
  {
    name: "Codex",
    model: ({ base, key, context }) => (
      <ol>
        <li>
          Lege im Ordner „.codex“ in deinem Benutzerordner die Datei „buendel.config.toml“ mit diesem Inhalt an:
          <Snippet
            text={[
              'model = "buendel"', 'model_provider = "buendel"', `model_context_window = ${context}`, "",
              "[model_providers.buendel]", 'name = "Bündel"', `base_url = "${base}/v1"`, 'wire_api = "responses"', `experimental_bearer_token = "${key}"`,
            ].join("\n")}
          />
        </li>
        <li>Starte Codex damit. Ohne den Zusatz arbeitet es wie bisher: <Snippet text="codex -p buendel" /></li>
      </ol>
    ),
    mcp: ({ base, key }) => (
      <>
        <p>Hänge das an die Datei „config.toml“ im Ordner „.codex“ an. Das gilt auch für Codex in IntelliJ.</p>
        <Snippet text={["[mcp_servers.buendel]", `url = "${base}/mcp"`, `http_headers = { Authorization = "Bearer ${key}" }`, "tool_timeout_sec = 900"].join("\n")} />
      </>
    ),
  },
  {
    name: "Claude Code",
    mcp: ({ base, key }) => (
      <>
        <p>Führe das einmal in einem Terminal aus:</p>
        <Snippet text={`claude mcp add --transport http --scope user buendel ${base}/mcp --header "Authorization: Bearer ${key}"`} />
      </>
    ),
  },
  {
    name: "Cursor",
    mcp: (door) => (
      <>
        <p>Trage das in die Datei „mcp.json“ im Ordner „.cursor“ in deinem Benutzerordner ein:</p>
        <Snippet text={json({ mcpServers: { buendel: entry(door) } })} />
        <p className="hint">Als Modell geht es in Cursor nicht: Cursor fragt über seine eigenen Server, und die erreichen deine Geräte nicht.</p>
      </>
    ),
  },
  {
    name: "VS Code",
    mcp: (door) => (
      <>
        <p>Rufe mit Strg+Umschalt+P „MCP: Open User Configuration“ auf und trage das ein:</p>
        <Snippet text={json({ servers: { buendel: entry(door, "http") } })} />
      </>
    ),
  },
  {
    name: "Andere",
    model: ({ base, key }) => (
      <>
        <p>Für Programme, in denen sich eine eigene OpenAI-Adresse eintragen lässt. Als Modell geht jeder Name.</p>
        <Values rows={[["Adresse", `${base}/v1`], ["Schlüssel", key]]} />
      </>
    ),
    mcp: ({ base, key }) => (
      <>
        <p>Für Programme, die MCP über HTTP verstehen.</p>
        <Values rows={[["Adresse", `${base}/mcp`], ["Kopfzeile", `Authorization: Bearer ${key}`]]} />
      </>
    ),
  },
];

/** Fertige Einträge für andere Programme. [base] ist die Adresse, unter der sie Bündel erreichen. */
export function Programs({ base }: { base: string }) {
  const { state } = useApp();
  const [name, setName] = useState(PROGRAMS[0]!.name);
  const program = PROGRAMS.find((p) => p.name === name)!;
  const door = { base, key: state.pc!.apiKey, context: Math.max(state.session?.context ?? 0, 32768) };
  return (
    <div className="programs">
      <div className="picks" role="radiogroup" aria-label="Programm">
        {PROGRAMS.map((p) => (
          <label key={p.name}>
            <input type="radio" name="programm" checked={p.name === name} onChange={() => setName(p.name)} />
            {p.name}
          </label>
        ))}
      </div>
      {program.model && (
        <article>
          <h3>Als Modell</h3>
          <p className="hint">{name === "IntelliJ" ? "Der AI Assistant antwortet dann mit deinem Bündel statt aus der Cloud." : "Das Programm arbeitet dann mit deinem Bündel statt mit der Cloud."}</p>
          {program.model(door)}
        </article>
      )}
      <article>
        <h3>Als Werkzeug über MCP</h3>
        <p className="hint">Das Programm behält sein eigenes Modell und kann Aufgaben an dein Bündel abgeben, auch Bilder.</p>
        {program.mcp(door)}
      </article>
    </div>
  );
}

function Values({ rows }: { rows: [string, string][] }) {
  return (
    <dl className="values">
      {rows.map(([label, value]) => (
        <div key={label}><dt>{label}</dt><dd>{value}</dd><Copy text={value} /></div>
      ))}
    </dl>
  );
}

function Snippet({ text }: { text: string }) {
  return (
    <div className="snippet">
      <pre>{text}</pre>
      <Copy text={text} />
    </div>
  );
}
