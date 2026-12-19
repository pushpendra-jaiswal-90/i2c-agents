// Minimal zero-dependency mock OIDC provider (Authorization Code + PKCE S256 + RS256 JWKS + refresh tokens).
// Used by tests/oidc.sh to test the real Next.js BFF and Scala API end to end without an external IdP.
import http from "node:http";
import { createHash, generateKeyPairSync, randomBytes, sign } from "node:crypto";

const port = Number(process.env.MOCK_OIDC_PORT || 18920);
const clientId = process.env.MOCK_OIDC_CLIENT_ID || "i2c-test-client";
const clientSecret = process.env.MOCK_OIDC_CLIENT_SECRET || "i2c-test-secret";
const issuer = `http://127.0.0.1:${port}`;
const kid = "mock-key-1";

const { publicKey, privateKey } = generateKeyPairSync("rsa", { modulusLength: 2048 });
const publicJwk = {
  ...publicKey.export({ format: "jwk" }),
  use: "sig",
  alg: "RS256",
  kid,
};

let nextUser = {
  sub: "user-anita",
  email: "anita@firm.com",
  email_verified: true,
  name: "Anita Rao",
  groups: ["i2c-managers"],
  ttlSec: 3600,
  badNonce: false,
};

const codes = new Map();
const refreshTokens = new Map();

function b64url(input) {
  return Buffer.from(input).toString("base64url");
}

function signIdToken(user, nonce, audience = clientId) {
  const now = Math.floor(Date.now() / 1000);
  const header = { alg: "RS256", typ: "JWT", kid };
  const payload = {
    iss: issuer,
    aud: audience,
    sub: user.sub,
    email: user.email,
    email_verified: user.email_verified,
    name: user.name,
    groups: user.groups || [],
    nonce: user.badNonce ? "wrong-nonce" : nonce,
    iat: now,
    exp: now + (user.ttlSec ?? 3600),
  };
  const input = `${b64url(JSON.stringify(header))}.${b64url(JSON.stringify(payload))}`;
  const sig = sign("RSA-SHA256", Buffer.from(input), privateKey).toString("base64url");
  return `${input}.${sig}`;
}

function sendJson(res, status, data) {
  res.writeHead(status, { "Content-Type": "application/json", "Cache-Control": "no-store" });
  res.end(JSON.stringify(data));
}

function readBody(req) {
  return new Promise((resolve) => {
    const chunks = [];
    req.on("data", (c) => chunks.push(c));
    req.on("end", () => resolve(Buffer.concat(chunks).toString("utf8")));
  });
}

const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, issuer);

  if (req.method === "GET" && url.pathname === "/.well-known/openid-configuration") {
    return sendJson(res, 200, {
      issuer,
      authorization_endpoint: `${issuer}/authorize`,
      token_endpoint: `${issuer}/token`,
      jwks_uri: `${issuer}/jwks`,
      response_types_supported: ["code"],
      code_challenge_methods_supported: ["S256"],
      id_token_signing_alg_values_supported: ["RS256"],
    });
  }

  if (req.method === "GET" && url.pathname === "/jwks") {
    return sendJson(res, 200, { keys: [publicJwk] });
  }

  if (req.method === "POST" && url.pathname === "/__set_user") {
    const body = JSON.parse(await readBody(req));
    nextUser = { ...nextUser, ...body };
    return sendJson(res, 200, { ok: true, user: nextUser });
  }

  if (req.method === "GET" && url.pathname === "/authorize") {
    const p = url.searchParams;
    if (p.get("response_type") !== "code" || p.get("client_id") !== clientId) {
      return sendJson(res, 400, { error: "invalid_request" });
    }
    if (p.get("code_challenge_method") !== "S256" || !p.get("code_challenge")) {
      return sendJson(res, 400, { error: "invalid_pkce" });
    }
    const redirectUri = p.get("redirect_uri");
    const state = p.get("state");
    const code = randomBytes(24).toString("base64url");
    codes.set(code, {
      redirectUri,
      codeChallenge: p.get("code_challenge"),
      nonce: p.get("nonce"),
      scope: p.get("scope") || "",
      user: { ...nextUser },
    });
    const out = new URL(redirectUri);
    out.searchParams.set("code", code);
    if (state) out.searchParams.set("state", state);
    res.writeHead(302, { Location: out.toString(), "Cache-Control": "no-store" });
    return res.end();
  }

  if (req.method === "POST" && url.pathname === "/token") {
    const form = new URLSearchParams(await readBody(req));
    if (form.get("client_id") !== clientId || form.get("client_secret") !== clientSecret) {
      return sendJson(res, 401, { error: "invalid_client" });
    }

    const grant = form.get("grant_type");
    if (grant === "authorization_code") {
      const code = form.get("code");
      const entry = codes.get(code);
      codes.delete(code);
      if (!entry || form.get("redirect_uri") !== entry.redirectUri) {
        return sendJson(res, 400, { error: "invalid_grant" });
      }
      const verifier = form.get("code_verifier") || "";
      const challenge = createHash("sha256").update(verifier).digest("base64url");
      if (challenge !== entry.codeChallenge) {
        return sendJson(res, 400, { error: "invalid_pkce_verifier" });
      }
      const idToken = signIdToken(entry.user, entry.nonce);
      const result = {
        token_type: "Bearer",
        id_token: idToken,
        access_token: idToken,
        expires_in: entry.user.ttlSec ?? 3600,
      };
      if (entry.scope.split(/\s+/).includes("offline_access")) {
        const rt = randomBytes(24).toString("base64url");
        refreshTokens.set(rt, { user: entry.user, nonce: entry.nonce });
        result.refresh_token = rt;
      }
      return sendJson(res, 200, result);
    }

    if (grant === "refresh_token") {
      const rt = form.get("refresh_token");
      const entry = refreshTokens.get(rt);
      if (!entry) return sendJson(res, 400, { error: "invalid_grant" });
      const newUser = { ...entry.user, ttlSec: 3600 };
      const idToken = signIdToken(newUser, entry.nonce);
      return sendJson(res, 200, {
        token_type: "Bearer",
        id_token: idToken,
        access_token: idToken,
        expires_in: 3600,
        refresh_token: rt,
      });
    }

    return sendJson(res, 400, { error: "unsupported_grant_type" });
  }

  sendJson(res, 404, { error: "not_found" });
});

server.listen(port, "127.0.0.1", () => {
  console.log(`Mock OIDC listening on ${issuer}`);
});
