// How long a stream link from a server keeps working, learned from the
// server itself (the TV app's LinkLifetime, the same rules).
//
// On the TV every match on the cast route died at exactly 15 minutes
// (2026-12-05); the cause was the TV's own header memory, but a refused
// playlist then ended the stream, where a fresh link from the same route
// would have carried on. Here too: a link that played for a while and is
// then refused counts as expired, is renewed from the same route while the
// picture plays on, and its age is remembered so later links from that
// server are renewed a little before it. On the cast route the chunks carry
// no token and keep their names, so the new playlist simply carries on.

const KEY = "live_link_life";

/** Refused younger than this: refused, not expired. */
export const MIN_EXPIRY_MS = 5 * 60_000;

/** Renew this long before the lifetime is up (a renewal takes 4-20 s). */
const MARGIN_MS = 90_000;

/** `4169it.7odxv0l067ka.net:8443` -> `7odxv0l067ka.net`. */
export function family(host: string): string {
  const labels = host.split(":")[0].toLowerCase().split(".").filter(Boolean);
  return labels.length <= 2 ? labels.join(".") : labels.slice(-2).join(".");
}

function read(): Record<string, number> {
  try {
    const v = JSON.parse(localStorage.getItem(KEY) || "{}");
    return v && typeof v === "object" ? (v as Record<string, number>) : {};
  } catch {
    return {};
  }
}

/** Age after which a link from [host] should be renewed; null when its links
 *  have never been seen to expire. */
export function renewAfterMs(host: string): number | null {
  const life = read()[family(host)];
  if (!(life > 0)) return null;
  return Math.max(life - MARGIN_MS, Math.round(life * 0.75));
}

/** A link from [host] that had been playing was refused at [ageMs]. */
export function noteExpired(host: string, ageMs: number) {
  if (ageMs < MIN_EXPIRY_MS) return;
  try {
    const m = read();
    const f = family(host);
    // The shortest seen wins: renewing early costs one quiet lookup,
    // renewing late drops the picture.
    m[f] = m[f] > 0 ? Math.min(m[f], ageMs) : ageMs;
    localStorage.setItem(KEY, JSON.stringify(m));
  } catch {
    // Storage refused: renewal on refusal still works, just not ahead of it.
  }
}
