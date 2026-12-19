import { NextResponse } from "next/server";
import {
  decodeJwtPayload,
  discover,
  exchangeCode,
  getOidcConfig,
  pkceChallenge,
  randomToken,
  redirectUriFor,
  timingSafeEqualStr,
} from "@/lib/oidc";
import {
  authCookieName,
  authCookieOptions,
  consumePendingAuth,
  createPendingAuth,
  createSession,
  deleteSession,
  pendingAuthLifetime,
  safeReturnPath,
  sessionCookieName,
  sessionCookieOptions,
  sessionLifetime,
} from "@/lib/sessions";

export const dynamic = "force-dynamic";

function redirectWithError(request, code) {
  const host = request.headers.get("host");
  const proto = process.env.I2C_SECURE_COOKIE === "true" ? "https" : "http";
  const target = new URL(`${proto}://${host}/`);
  target.searchParams.set("auth_error", code);
  const res = NextResponse.redirect(target);
  res.cookies.set(authCookieName(), "", { ...authCookieOptions(), maxAge: 0 });
  return res;
}

function safeRedirect(request, path) {
  const host = request.headers.get("host");
  const proto = process.env.I2C_SECURE_COOKIE === "true" ? "https" : "http";
  return new URL(safeReturnPath(path), `${proto}://${host}`);
}

export async function GET(request, { params }) {
  const { action } = await params;

  if (action === "config") {
    try {
      const cfg = getOidcConfig();
      return NextResponse.json(
        { oidc: cfg.enabled, label: cfg.label, keyEnabled: cfg.keyEnabled },
        { headers: { "Cache-Control": "no-store" } },
      );
    } catch {
      return NextResponse.json(
        { oidc: false, label: "SSO", keyEnabled: process.env.I2C_ALLOW_KEY_LOGIN !== "false" },
        { headers: { "Cache-Control": "no-store" } },
      );
    }
  }

  let cfg;
  try {
    cfg = getOidcConfig();
  } catch {
    return redirectWithError(request, "misconfigured");
  }
  if (!cfg.enabled) {
    return NextResponse.json({ error: "oidc_disabled", message: "OAuth sign-in is not configured." }, { status: 404 });
  }

  const url = new URL(request.url);

  if (action === "login") {
    try {
      const doc = await discover(cfg);
      const state = randomToken();
      const nonce = randomToken();
      const codeVerifier = randomToken();
      const returnTo = safeReturnPath(url.searchParams.get("next"));
      const pendingId = createPendingAuth({ state, nonce, codeVerifier, returnTo });
      if (!pendingId) return new Response(null, { status: 503 });

      const authUrl = new URL(doc.authorization_endpoint);
      authUrl.searchParams.set("response_type", "code");
      authUrl.searchParams.set("client_id", cfg.clientId);
      authUrl.searchParams.set("redirect_uri", redirectUriFor(request, cfg));
      authUrl.searchParams.set("scope", cfg.scopes);
      authUrl.searchParams.set("state", state);
      authUrl.searchParams.set("nonce", nonce);
      authUrl.searchParams.set("code_challenge", pkceChallenge(codeVerifier));
      authUrl.searchParams.set("code_challenge_method", "S256");

      const res = NextResponse.redirect(authUrl);
      res.headers.set("Cache-Control", "no-store");
      res.cookies.set(authCookieName(), pendingId, { ...authCookieOptions(), maxAge: pendingAuthLifetime });
      return res;
    } catch {
      return redirectWithError(request, "unavailable");
    }
  }

  if (action === "callback") {
    if (url.searchParams.get("error")) {
      return redirectWithError(request, "denied");
    }
    const code = url.searchParams.get("code");
    const state = url.searchParams.get("state");
    const pendingId = request.cookies.get(authCookieName())?.value;
    const pending = consumePendingAuth(pendingId);
    if (!code || !state || !pending || !timingSafeEqualStr(state, pending.state)) {
      return redirectWithError(request, "invalid_state");
    }

    try {
      const doc = await discover(cfg);
      const tokens = await exchangeCode(cfg, doc, {
        code,
        codeVerifier: pending.codeVerifier,
        redirectUri: redirectUriFor(request, cfg),
      });
      const idToken = tokens.id_token;
      if (!idToken) return redirectWithError(request, "invalid_token");

      // Validate signature, issuer, audience, expiry, and workspace allowlist in the Scala API first.
      const api = (process.env.I2C_API_URL || "http://localhost:8090").replace(/\/$/, "");
      const meRes = await fetch(`${api}/api/me`, {
        method: "GET",
        headers: { Authorization: `Bearer ${idToken}` },
        signal: AbortSignal.timeout(15_000),
        cache: "no-store",
      });
      if (meRes.status === 403) return redirectWithError(request, "not_allowed");
      if (meRes.status === 401) return redirectWithError(request, "invalid_token");
      if (!meRes.ok) return redirectWithError(request, "unavailable");

      // Now that the API has verified the JWT signature, verify the nonce claim matches our login request.
      const payload = decodeJwtPayload(idToken);
      if (!payload || !timingSafeEqualStr(payload.nonce, pending.nonce)) {
        return redirectWithError(request, "invalid_state");
      }

      const existing = request.cookies.get(sessionCookieName())?.value;
      deleteSession(existing);
      const sid = createSession({
        auth: `Bearer ${idToken}`,
        authType: "oidc",
        idTokenExp: typeof payload.exp === "number" ? payload.exp * 1000 : null,
        refreshToken: tokens.refresh_token || null,
      });
      if (!sid) return new Response(null, { status: 503 });

      const res = NextResponse.redirect(safeRedirect(request, pending.returnTo));
      res.headers.set("Cache-Control", "no-store");
      res.cookies.set(authCookieName(), "", { ...authCookieOptions(), maxAge: 0 });
      res.cookies.set(sessionCookieName(), sid, { ...sessionCookieOptions(), maxAge: sessionLifetime });
      return res;
    } catch {
      return redirectWithError(request, "unavailable");
    }
  }

  return new Response(null, { status: 404 });
}
