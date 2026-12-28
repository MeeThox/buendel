import { room, type State } from "./api";

export type Bunch = { id: string; name: string; stalks: number; grown: number };

const SHADES = ["#e6c581", "#b8935a", "#f4e3bd", "#96774a", "#d6ab5c", "#c9b48a"];
export const shade = (index: number) => SHADES[index % SHADES.length]!;

/**
 * Was die Garbe zeigt. Läuft ein geteiltes Modell, ist jeder Halm eine Schicht. Sonst steht ein Halm
 * für ein halbes Gigabyte Arbeitsspeicher, den das Gerät beisteuert.
 */
export function bunches(state: State): Bunch[] {
  const session = state.session;
  if (session?.mode === "SPLIT" && session.phase !== "FAILED" && session.members.some((m) => m.until > m.from)) {
    return session.members.map((member, i) => ({
      id: member.id,
      name: member.name,
      stalks: Math.max(1, member.until - member.from),
      grown: i === 0 || session.phase === "READY" ? 1 : (session.progress ?? 0),
    }));
  }
  const phones = [state.self, ...state.peers.filter((p) => p.online && p.info).map((p) => p.info!)];
  return phones.map((phone) => ({ id: phone.id, name: phone.name, stalks: Math.max(2, Math.round(room(phone) / 5e8)), grown: 1 }));
}

const WIDTH = 360;
const HEIGHT = 224;
const WAIST = 152;
const GAP = 1.6;

/** Die Garbe: viele Halme, zusammengebunden. Mehr Geräte machen sie sichtbar dicker. */
export function Sheaf({ groups, working }: { groups: Bunch[]; working: boolean }) {
  const total = groups.reduce((sum, group) => sum + group.stalks, 0);
  const span = total - 1 + GAP * (groups.length - 1);
  const top = Math.min(158, 14 + total * 5.2);
  const waist = Math.min(17, 2 + total * 0.5);
  const foot = Math.min(66, 6 + total * 1.9);

  let place = 0;
  let index = 0;
  return (
    <svg className="sheaf" data-working={working} viewBox={`0 0 ${WIDTH} ${HEIGHT}`} role="img" aria-label={`Garbe aus ${groups.map((g) => g.name).join(", ")}`}>
      {groups.map((group, g) => {
        const stalks = Array.from({ length: group.stalks }, (_, i) => {
          const u = span > 0 ? ((place + i) / span) * 2 - 1 : 0;
          const wobble = Math.sin((index + 1) * 12.9898) * 0.5;
          const x = WIDTH / 2 + u * top;
          const y = 16 + u * u * 44 + (wobble + 0.5) * 16;
          const mid = WIDTH / 2 + u * waist;
          const base = WIDTH / 2 + u * foot;
          const d = `M${base} ${HEIGHT - 8 - Math.abs(wobble) * 10} Q${mid + (base - mid) * 0.15} ${WAIST + 28} ${mid} ${WAIST} Q${mid + (x - mid) * 0.22} ${WAIST - 56} ${x} ${y}`;
          const order = index++;
          return (
            <g key={order} className="stalk" style={{ animationDelay: `${order * 28}ms` }}>
              {group.grown < 1 && <path className="waiting-stalk" d={d} strokeWidth={1.5} />}
              <path d={d} pathLength={1} strokeWidth={1.5} strokeDasharray={1} strokeDashoffset={1 - group.grown} opacity={group.grown > 0 ? 1 : 0} />
              <path className="ear" d={d} pathLength={1} strokeWidth={4.4} strokeDasharray="0.1 1" strokeDashoffset={-0.89} opacity={group.grown >= 1 ? 1 : 0} />
            </g>
          );
        });
        place += group.stalks + GAP;
        return (
          <g key={group.id} stroke={shade(g)} fill="none" strokeLinecap="round">
            {stalks}
          </g>
        );
      })}
      <rect className="band" x={WIDTH / 2 - waist - 5} y={WAIST - 6} width={waist * 2 + 10} height={12} rx={4} />
    </svg>
  );
}
