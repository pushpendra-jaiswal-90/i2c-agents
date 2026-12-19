import { NextResponse } from "next/server";
// Forwards /api/* to the Scala API. I2C_API_URL is read on every request (not baked in at build time), so one image
// works with any API address: docker compose sets http://api:8090; `npm run dev` defaults to http://localhost:8090.
export const dynamic = "force-dynamic";

// Single web process per workspace. Only an opaque, revocable ID leaves the server.
const sessions = new Map();
const lifetime = 12 * 60 * 60;
const hopByHop = new Set(["connection", "keep-alive", "transfer-encoding", "upgrade", "host", "content-length"]);

async function forward(request, { params }) {
  const api = (process.env.I2C_API_URL || "http://localhost:8090").replace(/\/$/, "");
  const { path } = await params;
  const url = new URL(request.url);
  const session = path.length === 1 && path[0] === "session";
  const cookie = "i2c_session_" + (process.env.I2C_WORKSPACE || "local");
  const options = { path: "/api", httpOnly: true, sameSite: "strict", secure: process.env.I2C_SECURE_COOKIE === "true" };
  if (request.headers.has("origin") && request.headers.get("origin") !== "http://" + request.headers.get("host")
      && request.headers.get("origin") !== "https://" + request.headers.get("host")) {
    return new Response(null, { status: 403 });
  }
  const id = request.cookies.get(cookie)?.value;
  if (session && request.method === "DELETE") {
    sessions.delete(id);
    const response = NextResponse.json({ ok: true });
    response.cookies.set(cookie, "", { ...options, maxAge: 0 });
    return response;
  }
  if (session && request.method !== "POST") return new Response(null, { status: 405 });
  const target = session ? api + "/api/me" : `${api}/api/${path.map(encodeURIComponent).join("/")}${url.search}`;
  const headers = new Headers();
  for (const [k, v] of request.headers) if (!hopByHop.has(k.toLowerCase())) headers.set(k, v);
  headers.delete("cookie");
  const saved = sessions.get(id);
  if (saved && saved.until <= Date.now()) sessions.delete(id);
  if (!session && sessions.has(id) && !headers.has("authorization") && ["t", "me", "tenants"].includes(path[0])) {
    headers.set("authorization", saved.auth);
  }
  const hasBody = !session && !["GET", "HEAD"].includes(request.method);
  try {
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
      sessions.delete(id);
      for (const [sid, entry] of sessions) if (entry.until <= Date.now()) sessions.delete(sid);
      if (sessions.size >= 10000) return new Response(null, { status: 503 });
      const sid = crypto.randomUUID();
      sessions.set(sid, { auth: headers.get("authorization"), until: Date.now() + lifetime * 1000 });
      response.cookies.set(cookie, sid, { ...options, maxAge: lifetime });
      return response;
    }
    const out = new Headers();
    for (const k of ["content-type", "cache-control"]) if (res.headers.get(k)) out.set(k, res.headers.get(k));
    return new Response(await res.arrayBuffer(), { status: res.status, headers: out });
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
