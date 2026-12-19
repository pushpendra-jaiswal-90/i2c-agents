"use client";

import { createContext, useContext, useEffect, useState } from "react";
import { usePathname } from "next/navigation";

const Workspace = createContext(null);
export const useWorkspace = () => useContext(Workspace);

const AUTH_ERRORS = {
  denied: "Sign-in was canceled or denied by your identity provider.",
  invalid_state: "Your sign-in session expired or did not match. Please try again.",
  invalid_token: "Could not verify your sign-in token. Please try again.",
  not_allowed: "Your account is not authorized for this workspace.",
  misconfigured: "Single sign-on is misconfigured on the server.",
  unavailable: "Could not reach the identity provider or workspace.",
};

export default function AccessGate({ children }) {
  const path = usePathname();
  const publicPage = path === "/reply" || path === "/quote" || path === "/admin" || path.startsWith("/admin/") || path.startsWith("/pay/");
  const [member, setMember] = useState(null);
  const [authConfig, setAuthConfig] = useState({ oidc: false, label: "SSO", keyEnabled: true });
  const [busy, setBusy] = useState(true);
  const [error, setError] = useState("");
  const [demo, setDemo] = useState(false);
  const [sso, setSso] = useState(false);
  const [useKey, setUseKey] = useState(false);

  useEffect(() => {
    if (publicPage) return;
    let active = true;
    const params = new URLSearchParams(window.location.search);
    const authError = params.get("auth_error");
    if (authError && AUTH_ERRORS[authError]) {
      setError(AUTH_ERRORS[authError]);
      params.delete("auth_error");
      const rest = params.toString();
      window.history.replaceState({}, "", window.location.pathname + (rest ? "?" + rest : ""));
    }
    const configReq = fetch("/api/auth/config", { cache: "no-store" })
      .then(r => (r.ok ? r.json() : null))
      .then(cfg => { if (active && cfg) setAuthConfig(cfg); })
      .catch(() => {});
    const meReq = fetch("/api/me", { cache: "no-store" }).then(async res => {
      if (res.ok) {
        const data = await res.json();
        if (active) setMember(data);
      } else if (res.status !== 401) throw Error();
    }).catch(() => active && setError("Cannot reach the workspace."));
    Promise.all([configReq, meReq]).finally(() => active && setBusy(false));
    // password sign-in mode (I2C_AUTH=password): its own single sign-on, and the local demo button
    fetch("/api/sso", { cache: "no-store" }).then(r => r.ok ? r.json() : {}).then(d => active && setSso(!!d.enabled)).catch(() => {});
    fetch("/api/session", { cache: "no-store" }).then(res => res.ok ? res.json() : {})
      .then(data => active && setDemo(data.demo === true)).catch(() => {});
    const failed = params.get("sso");
    if (failed) setError("Single sign-on: " + failed);
    return () => { active = false; };
  }, [publicPage]);

  // A checkout can complete in another tab. Recheck access in the same session.
  useEffect(()=>{
    if(!member || publicPage) return;
    const controller=new AbortController();
    const refresh=async()=>{
      try {
        const r=await fetch("/api/me",{cache:"no-store",signal:controller.signal});
        if(r.status===401) setMember(null);
        if(r.ok) {
          const latest=await r.json();
          if(JSON.stringify(latest.modules)!==JSON.stringify(member.modules)) setMember(latest);
        }
      } catch { /* The API independently checks access on every request. */ }
    };
    window.addEventListener("focus",refresh);
    const timer=setInterval(refresh,60000);
    return ()=>{controller.abort();clearInterval(timer);window.removeEventListener("focus",refresh);};
  },[member,publicPage]);

  async function signIn(event) {
    event.preventDefault();
    const f = event.currentTarget.elements;
    if (useKey) await open("/api/session", { headers: { Authorization: "Bearer " + f.key.value.trim() } });
    else await open("/api/session", { headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ username: f.username.value.trim(), password: f.password.value }) });
  }

  async function open(url, init = {}) {
    setError("");
    setBusy(true);
    try {
      const res = await fetch(url, { method: "POST", ...init });
      if (res.ok) setMember(await res.json());
      else if (res.status === 429) setError("Too many attempts. Wait ten minutes and try again.");
      else setError(res.status === 401 ? (useKey ? "Check your workspace key." : "Check your sign-in name and password. Accounts lock for 15 minutes after 5 wrong passwords.") : "Workspace unavailable.");
    } catch { setError("Cannot reach the workspace."); }
    finally { setBusy(false); }
  }

  if (publicPage) return children;
  if (!member) {
    const loginHref = "/api/auth/login?next=" + encodeURIComponent(path && path.startsWith("/") ? path : "/");
    return <div className="page">
      <h1>Sign in</h1>
      {authConfig.oidc && <div className="row">
        <a className="button" href={loginHref}>Sign in with {authConfig.label}</a>
      </div>}
      {sso && <div className="row"><a className="button" href="/api/sso/start">Sign in with your company account</a></div>}
      {authConfig.keyEnabled && <form onSubmit={signIn}>
        {(authConfig.oidc || sso) && <p className="muted small">Or sign in here:</p>}
        {useKey
          ? <div className="row"><label>Workspace key <input name="key" type="password" required autoComplete="current-password" /></label></div>
          : <div className="row">
              <label>Sign-in name <input name="username" required autoComplete="username" /></label>
              <label>Password <input name="password" type="password" required autoComplete="current-password" /></label>
            </div>}
        <div className="row"><button disabled={busy}>Sign in</button>
          <button type="button" className="link" onClick={() => setUseKey(!useKey)}>{useKey ? "Use a password instead" : "Use a workspace key instead"}</button></div>
      </form>}
      {demo && <p><button type="button" disabled={busy} onClick={() => open("/api/session?demo=1")}>Sign in to demo</button>
        {" "}Local demo only: no key needed.</p>}
      <p role="alert">{error}</p>
    </div>;
  }
  const has = (perm) => (member.permissions || []).includes(perm);
  // the architecture's roles shown with the console's earlier role checks (the API decides in the end)
  const legacy = { owner: ["manager", "operator", "approver", "treasury"], ar_manager: ["manager", "operator", "approver"],
    cash_analyst: ["operator"], collector: ["operator"], credit_manager: ["operator"], deductions_analyst: ["operator"],
    billing_specialist: ["operator"], platform_admin: ["manager"], controller: ["viewer"], ai_engineer: ["viewer"] };
  const can = (...roles) => member.role === "individual" || member.role === "owner"
    || roles.includes(member.role) || roles.some(r => (legacy[member.role] || []).includes(r));
  const keyRoles = ["manager", "operator", "approver", "treasury", "viewer"];
  return <Workspace.Provider value={{...member, can, has}}>
    <div className="row member">
      <span className="avatar" aria-hidden="true">{(member.name || "?").trim().charAt(0).toUpperCase()}</span>
      <strong title={member.email || undefined}>{member.name}</strong>
      <span className="role">{member.role === "individual" ? "Individual" : keyRoles.includes(member.role) ? "Enterprise · " + member.role : member.role.replaceAll("_", " ")}</span>
      <button className="link" onClick={async () => {
        const res = await fetch("/api/session", { method: "DELETE" });
        if (res.ok) { sessionStorage.removeItem("i2c-admin-token"); location.replace("/"); }
        else setError("Sign out failed. Please retry.");
      }}>Sign out</button>
      {error && <span role="alert">{error}</span>}
    </div>
    {path === "/onboard" && !can("manager") ? <p>Ask a manager to onboard companies.</p> : children}
  </Workspace.Provider>;
}
