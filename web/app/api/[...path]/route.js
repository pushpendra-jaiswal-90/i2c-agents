// Forwards /api/* to the Scala API. I2C_API_URL is read on every request (not baked in at build time), so one image
// works with any API address: docker compose sets http://api:8090; `npm run dev` defaults to http://localhost:8090.
export const dynamic = "force-dynamic";

const hopByHop = new Set(["connection", "keep-alive", "transfer-encoding", "upgrade", "host", "content-length"]);

async function forward(request, { params }) {
  const api = (process.env.I2C_API_URL || "http://localhost:8090").replace(/\/$/, "");
  const { path } = await params;
  const url = new URL(request.url);
  const target = `${api}/api/${path.map(encodeURIComponent).join("/")}${url.search}`;
  const headers = new Headers();
  for (const [k, v] of request.headers) if (!hopByHop.has(k.toLowerCase())) headers.set(k, v);
  const hasBody = !["GET", "HEAD"].includes(request.method);
  try {
    const res = await fetch(target, {
      method: request.method,
      headers,
      body: hasBody ? await request.text() : undefined,
      // agent runs (cash application, payment release) can take minutes
      signal: AbortSignal.timeout(180_000),
      cache: "no-store",
    });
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
