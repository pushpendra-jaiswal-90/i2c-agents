import { createHash, randomBytes, timingSafeEqual } from "node:crypto";

const DISCOVERY_TTL_MS = 60 * 60 * 1000;
const discoveryCache = globalThis.__i2cOidcDiscovery || (globalThis.__i2cOidcDiscovery = new Map());

function isLoopback(host) {
  const h = String(host || "").toLowerCase();
  return h === "localhost" || h === "127.0.0.1" || h === "::1" || h === "[::1]";
}

export function validateOidcUrl(raw, allowInsecure, label) {
  const url = new URL(raw);
  const ok = url.protocol === "https:" || (url.protocol === "http:" && (allowInsecure || isLoopback(url.hostname)));
  if (!ok) throw new Error(`${label} must use https://`);
  return url;
}

function inferLabel(issuer) {
  try {
    const host = new URL(issuer).hostname.toLowerCase();
    if (host === "accounts.google.com") return "Google";
    if (host === "login.microsoftonline.com" || host.endsWith(".ciamlogin.com")) return "Microsoft";
    if (host.endsWith(".okta.com") || host.endsWith(".oktapreview.com")) return "Okta";
    if (host.endsWith(".auth0.com")) return "Auth0";
  } catch {
    // ignore
  }
  return "SSO";
}

export function getOidcConfig() {
  const issuer = (process.env.I2C_OIDC_ISSUER || "").trim();
  const clientId = (process.env.I2C_OIDC_CLIENT_ID || "").trim();
  const keyEnabled = process.env.I2C_ALLOW_KEY_LOGIN !== "false";
  if (!issuer || !clientId) {
    return { enabled: false, keyEnabled, label: "SSO" };
  }
  const allowInsecure = process.env.I2C_OIDC_ALLOW_INSECURE === "true";
  validateOidcUrl(issuer, allowInsecure, "I2C_OIDC_ISSUER");
  const redirectUri = (process.env.I2C_OIDC_REDIRECT_URI || "").trim() || null;
  if (redirectUri) validateOidcUrl(redirectUri, allowInsecure, "I2C_OIDC_REDIRECT_URI");
  return {
    enabled: true,
    keyEnabled,
    issuer,
    clientId,
    clientSecret: (process.env.I2C_OIDC_CLIENT_SECRET || "").trim() || null,
    redirectUri,
    scopes: (process.env.I2C_OIDC_SCOPES || "openid profile email").trim(),
    label: (process.env.I2C_OIDC_LABEL || "").trim() || inferLabel(issuer),
    allowInsecure,
  };
}

export async function discover(cfg) {
  const cached = discoveryCache.get(cfg.issuer);
  if (cached && cached.until > Date.now()) return cached.doc;
  const discoveryUrl = validateOidcUrl(
    cfg.issuer.replace(/\/$/, "") + "/.well-known/openid-configuration",
    cfg.allowInsecure,
    "OIDC discovery URL",
  );
  const res = await fetch(discoveryUrl, { signal: AbortSignal.timeout(8_000), cache: "no-store", redirect: "error" });
  if (!res.ok) throw new Error(`OIDC discovery returned HTTP ${res.status}`);
  const doc = await res.json();
  if (doc.issuer !== cfg.issuer) throw new Error("OIDC discovery issuer mismatch");
  validateOidcUrl(doc.authorization_endpoint, cfg.allowInsecure, "authorization_endpoint");
  validateOidcUrl(doc.token_endpoint, cfg.allowInsecure, "token_endpoint");
  discoveryCache.set(cfg.issuer, { doc, until: Date.now() + DISCOVERY_TTL_MS });
  return doc;
}

export function redirectUriFor(request, cfg) {
  if (cfg.redirectUri) return cfg.redirectUri;
  const host = request.headers.get("host");
  const proto = process.env.I2C_SECURE_COOKIE === "true" ? "https" : "http";
  return `${proto}://${host}/api/auth/callback`;
}

export function randomToken() {
  return randomBytes(32).toString("base64url");
}

export function pkceChallenge(verifier) {
  return createHash("sha256").update(verifier).digest("base64url");
}

export function timingSafeEqualStr(a, b) {
  if (typeof a !== "string" || typeof b !== "string") return false;
  const bufA = Buffer.from(a);
  const bufB = Buffer.from(b);
  if (bufA.length !== bufB.length) return false;
  return timingSafeEqual(bufA, bufB);
}

export function decodeJwtPayload(token) {
  const parts = String(token || "").split(".");
  if (parts.length !== 3) return null;
  try {
    return JSON.parse(Buffer.from(parts[1], "base64url").toString("utf8"));
  } catch {
    return null;
  }
}

export async function exchangeCode(cfg, doc, { code, codeVerifier, redirectUri }) {
  const body = new URLSearchParams({
    grant_type: "authorization_code",
    code,
    redirect_uri: redirectUri,
    client_id: cfg.clientId,
    code_verifier: codeVerifier,
  });
  if (cfg.clientSecret) body.set("client_secret", cfg.clientSecret);
  const res = await fetch(doc.token_endpoint, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded", Accept: "application/json" },
    body,
    signal: AbortSignal.timeout(10_000),
    cache: "no-store",
    redirect: "error",
  });
  if (!res.ok) throw new Error(`Token exchange returned HTTP ${res.status}`);
  return res.json();
}

export async function refreshIdToken(cfg, refreshToken) {
  if (!cfg.enabled || !refreshToken) return null;
  const doc = await discover(cfg);
  const body = new URLSearchParams({
    grant_type: "refresh_token",
    refresh_token: refreshToken,
    client_id: cfg.clientId,
  });
  if (cfg.clientSecret) body.set("client_secret", cfg.clientSecret);
  const res = await fetch(doc.token_endpoint, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded", Accept: "application/json" },
    body,
    signal: AbortSignal.timeout(10_000),
    cache: "no-store",
    redirect: "error",
  });
  if (!res.ok) return null;
  const tokens = await res.json();
  if (!tokens.id_token) return null;
  const payload = decodeJwtPayload(tokens.id_token);
  return {
    idToken: tokens.id_token,
    idTokenExp: typeof payload?.exp === "number" ? payload.exp * 1000 : null,
    refreshToken: tokens.refresh_token || refreshToken,
  };
}
