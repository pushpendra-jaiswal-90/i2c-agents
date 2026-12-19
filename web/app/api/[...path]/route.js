import { createHash } from "node:crypto";
import { NextResponse } from "next/server";
import { getOidcConfig, refreshIdToken } from "@/lib/oidc";
import {
  createSession,
  deleteSession,
  getSession,
  sessionCookieName,
  sessionCookieOptions,
  sessionLifetime,
} from "@/lib/sessions";
// Forwards /api/* to the Scala API. I2C_API_URL is read on every request (not baked in at build time), so one image
// works with any API address: docker compose sets http://api:8090; `npm run dev` defaults to http://localhost:8090.
export const dynamic = "force-dynamic";

const hopByHop = new Set(["connection", "keep-alive", "transfer-encoding", "upgrade", "host", "content-length"]);

async function maybeRefreshOidc(saved) {
  if (!saved || saved.authType !== "oidc" || !saved.refreshToken || !saved.idTokenExp) return;
  if (saved.idTokenExp - Date.now() > 30_000) return;
  try {
    const cfg = getOidcConfig();
    const refreshed = await refreshIdToken(cfg, saved.refreshToken);
    if (refreshed) {
      saved.auth = `Bearer ${refreshed.idToken}`;
      saved.idTokenExp = refreshed.idTokenExp;
      saved.refreshToken = refreshed.refreshToken;
    }
  } catch {
    // Let the upstream call return 401 so the user can re-authenticate cleanly.
  }
}

async function forward(request, { params }) {
  const api = (process.env.I2C_API_URL || "http://localhost:8090").replace(/\/$/, "");
  const { path } = await params;
  const url = new URL(request.url);
  if (path[0] === "billing") return new Response(null, { status: 404 });
  const session = path.length === 1 && path[0] === "session";
  const cookie = sessionCookieName();
  const options = sessionCookieOptions();
  if (request.headers.has("origin") && request.headers.get("origin") !== "http://" + request.headers.get("host")
      && request.headers.get("origin") !== "https://" + request.headers.get("host")) {
    return new Response(null, { status: 403 });
  }
  const id = request.cookies.get(cookie)?.value;
  // Single sign-on: /api/sso/start sends the browser to the identity provider; it comes back to /api/sso/callback,
  // where the API checks the code and the proxy keeps the session token server-side, as for a password sign-in.
  if (path[0] === "sso" && path.length === 2 && request.method === "GET") {
    const r = await fetch(`${api}/api/sso/${path[1] === "callback" ? "callback" : "start"}${url.search}`, { cache: "no-store", headers: { "x-forwarded-for": request.headers.get("x-forwarded-for") || "" } });
    const body = await r.json().catch(() => ({}));
    const home = new URL("/", url);
    if (path[1] === "start") return r.ok ? NextResponse.redirect(body.redirect) : NextResponse.redirect(new URL("/?sso=" + encodeURIComponent(body.message || "unavailable"), url));
    if (!r.ok || !body.token) { home.searchParams.set("sso", body.message || "Sign-in refused."); return NextResponse.redirect(home); }
    const response = NextResponse.redirect(home);
    deleteSession(id);
    const sid = createSession({ auth: "Bearer " + body.token, authType: "sso" });
    if (!sid) return new Response(null, { status: 503 });
    response.cookies.set(cookie, sid, { ...options, sameSite: "lax", maxAge: sessionLifetime });
    return response;
  }
  if (session && request.method === "DELETE") {
    const saved = getSession(id);
    if (saved?.auth?.startsWith("Bearer s.")) {
      await fetch(`${api}/api/logout`, { method: "POST", headers: { authorization: saved.auth } }).catch(() => null);
    }
    deleteSession(id);
    const response = NextResponse.json({ ok: true });
    response.cookies.set(cookie, "", { ...options, maxAge: 0 });
    return response;
  }
  // Demo shortcut: only with I2C_DEMO=true and a localhost address. It signs in with the workspace's own I2C_KEY,
  // which never leaves the server. GET tells the sign-in page whether to offer the button.
  const demo = process.env.I2C_DEMO === "true" && !!process.env.I2C_DEMO_KEY && process.env.I2C_ALLOW_KEY_LOGIN !== "false"
    && /^(localhost|127\.0\.0\.1|\[::1\])(:\d+)?$/.test(request.headers.get("host") || "");
  if (session && request.method === "GET") return NextResponse.json({ demo }, { headers: { "Cache-Control": "no-store" } });
  if (session && request.method !== "POST") return new Response(null, { status: 405 });
  if (session && process.env.I2C_ALLOW_KEY_LOGIN === "false" && request.headers.has("authorization")) {
    return Response.json({ error: "key_login_disabled", message: "Use single sign-on to access this workspace." }, { status: 403 });
  }
  const target = session ? api + "/api/me" : `${api}/api/${path.map(encodeURIComponent).join("/")}${url.search}`;
  const headers = new Headers();
  for (const [k, v] of request.headers) if (!hopByHop.has(k.toLowerCase())) headers.set(k, v);
  headers.delete("cookie");
  // Password sign-in: {username, password} is exchanged for a session token here and never reaches the browser.
  if (session && request.method === "POST" && (request.headers.get("content-type") || "").includes("application/json")) {
    let creds = {};
    try { creds = await request.json(); } catch { /* empty body */ }
    if (creds.username && creds.password) {
      const r = await fetch(`${api}/api/login`, {
        method: "POST", cache: "no-store",
        headers: { "content-type": "application/json", "x-forwarded-for": request.headers.get("x-forwarded-for") || "" },
        body: JSON.stringify({ username: creds.username, password: creds.password }),
      }).catch(() => null);
      if (!r) return Response.json({ error: "api_unreachable", message: `Cannot reach the API at ${api}.` }, { status: 502 });
      const body = await r.json().catch(() => ({}));
      if (!r.ok) return Response.json(body, { status: r.status });
      headers.set("authorization", "Bearer " + body.token);
    }
  }
  if (session && url.searchParams.get("demo") === "1") {
    if (!demo) return new Response(null, { status: 403 });
    headers.set("authorization", "Bearer " + process.env.I2C_DEMO_KEY);
  }
  const saved = getSession(id);
  const usingCookieAuth = !session && Boolean(saved) && !headers.has("authorization") && ["t", "me", "tenants"].includes(path[0]);
  if (usingCookieAuth) {
    await maybeRefreshOidc(saved);
    headers.set("authorization", saved.auth);
  }
  const hasBody = !session && !["GET", "HEAD"].includes(request.method);
  try {
    if (path.length===4 && path[0]==="t" && path[2]==="demo-fx") {
      const tenant=path[1], side=path[3];
      if (!demo || request.method!=="GET" || !["ar","ap"].includes(side)) return new Response(null,{status:404});
      const snapshot=(await import("@/lib/demo-fx.json")).default;
      if (!Object.hasOwn(snapshot.firms,tenant)) return new Response(null,{status:404});
      const firm=snapshot.firms[tenant];
      // Apply the same company, role and paid-module checks as the underlying ledger.
      const practice=["sharma-ca","iyer-cs","mehta-law"].includes(tenant);
      const check=side==="ap" ? "bills" : practice ? "practice/today" : "invoices?limit=1";
      const auth=await fetch(api+"/api/t/"+encodeURIComponent(tenant)+"/"+check,{
        headers,cache:"no-store",signal:AbortSignal.timeout(10000),redirect:"error"
      });
      await auth.body?.cancel();
      if (!auth.ok) return Response.json({error:"unavailable"},{status:auth.status===401?401:403});
      const within=r=>r.side===side.toUpperCase();
      const replay=(await import("@/lib/demo-shadow.json")).default;
      const digest=createHash("sha256").update(JSON.stringify(snapshot)).digest("hex");
      const shadow=replay.mode==="shadow" && replay.asOf===snapshot.date && replay.snapshot===digest
        ? replay.firms[tenant]?.[side.toUpperCase()] : null;
      return Response.json({date:snapshot.date,base:firm.base,shadow,portfolio:firm.portfolio.filter(within),
        examples:firm.examples.filter(within)}, {headers:{"Cache-Control":"private, no-store"}});
    }
    const res = await fetch(target, {
      method: session ? "GET" : request.method,
      headers,
      body: hasBody ? await request.text() : undefined,
      // agent runs (cash application, payment release) can take minutes
      signal: AbortSignal.timeout(180_000),
      cache: "no-store",
    });
    if (session && res.ok) {
      const response = NextResponse.json(await res.json(), { headers: { "Cache-Control": "no-store" } });
      deleteSession(id);
      const sid = createSession({ auth: headers.get("authorization"), authType: headers.get("authorization").startsWith("Bearer s.") ? "password" : "key" });
      if (!sid) return new Response(null, { status: 503 });
      response.cookies.set(cookie, sid, { ...options, maxAge: sessionLifetime });
      return response;
    }
    const out = new Headers();
    for (const k of ["content-type", "cache-control"]) if (res.headers.get(k)) out.set(k, res.headers.get(k));
    const response = new Response(await res.arrayBuffer(), { status: res.status, headers: out });
    if (usingCookieAuth && res.status === 401) {
      deleteSession(id);
      const cleared = new NextResponse(response.body, { status: response.status, headers: response.headers });
      cleared.cookies.set(cookie, "", { ...options, maxAge: 0 });
      return cleared;
    }
    return response;
  } catch (e) {
    const timeout = e?.name === "TimeoutError";
    return Response.json(
      { error: timeout ? "api_timeout" : "api_unreachable", message: timeout ? "The API took longer than 3 minutes." : `Cannot reach the API at ${api}.` },
      { status: timeout ? 504 : 502 },
    );
  }
}

export const GET = forward;
export const POST = forward;
export const PUT = forward;
export const DELETE = forward;
export const PATCH = forward;
