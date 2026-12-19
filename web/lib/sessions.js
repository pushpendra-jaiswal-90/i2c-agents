// Shared in-memory session & pending-OAuth state for a single Next.js web process per workspace.
// Stored on globalThis so all App Router route handlers share one store.
const SESSION_LIFETIME_SEC = 12 * 60 * 60;
const PENDING_AUTH_LIFETIME_SEC = 5 * 60;
const MAX_SESSIONS = 10_000;
const MAX_PENDING = 2_000;

const store = globalThis.__i2cAuthStore || (globalThis.__i2cAuthStore = {
  sessions: new Map(),
  pending: new Map(),
});

export const sessionLifetime = SESSION_LIFETIME_SEC;
export const pendingAuthLifetime = PENDING_AUTH_LIFETIME_SEC;

export function sessionCookieName() {
  return "i2c_session_" + (process.env.I2C_WORKSPACE || "local");
}

export function sessionCookieOptions() {
  return {
    path: "/api",
    httpOnly: true,
    sameSite: "strict",
    secure: process.env.I2C_SECURE_COOKIE === "true",
  };
}

export function authCookieName() {
  return "i2c_oidc_" + (process.env.I2C_WORKSPACE || "local");
}

export function authCookieOptions() {
  return {
    path: "/api/auth",
    httpOnly: true,
    // Lax is required so the browser sends this cookie on the top-level GET callback from the IdP.
    sameSite: "lax",
    secure: process.env.I2C_SECURE_COOKIE === "true",
  };
}

function prune(map) {
  const now = Date.now();
  for (const [k, entry] of map) {
    if (!entry || entry.until <= now) map.delete(k);
  }
}

export function getSession(id) {
  if (!id) return null;
  const entry = store.sessions.get(id);
  if (!entry) return null;
  if (entry.until <= Date.now()) {
    store.sessions.delete(id);
    return null;
  }
  return entry;
}

export function createSession(entry) {
  prune(store.sessions);
  if (store.sessions.size >= MAX_SESSIONS) return null;
  const sid = crypto.randomUUID();
  store.sessions.set(sid, { ...entry, until: Date.now() + SESSION_LIFETIME_SEC * 1000 });
  return sid;
}

export function deleteSession(id) {
  if (id) store.sessions.delete(id);
}

export function createPendingAuth(entry) {
  prune(store.pending);
  if (store.pending.size >= MAX_PENDING) return null;
  const id = crypto.randomUUID();
  store.pending.set(id, { ...entry, until: Date.now() + PENDING_AUTH_LIFETIME_SEC * 1000 });
  return id;
}

export function consumePendingAuth(id) {
  if (!id) return null;
  const entry = store.pending.get(id);
  store.pending.delete(id);
  if (!entry || entry.until <= Date.now()) return null;
  return entry;
}

export function safeReturnPath(raw) {
  if (typeof raw !== "string" || !raw.startsWith("/") || raw.startsWith("//")) return "/";
  if (raw.includes("\\") || /[\r\n\0]/.test(raw)) return "/";
  return raw;
}
