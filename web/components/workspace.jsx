"use client";

import { createContext, useContext, useEffect, useState } from "react";
import { usePathname } from "next/navigation";

const Workspace = createContext(null);
export const useWorkspace = () => useContext(Workspace);

export default function AccessGate({ children }) {
  const path = usePathname();
  const publicPage = path === "/reply" || path === "/quote" || path === "/admin" || path.startsWith("/admin/") || path.startsWith("/pay/");
  const [member, setMember] = useState(null);
  const [busy, setBusy] = useState(true);
  const [error, setError] = useState("");

  useEffect(() => {
    if (publicPage) return;
    let active = true;
    fetch("/api/me", { cache: "no-store" }).then(async res => {
      if (res.ok) {
        const data = await res.json();
        if (active) setMember(data);
      } else if (res.status !== 401) throw Error();
    }).catch(() => active && setError("Cannot reach the workspace."))
      .finally(() => active && setBusy(false));
    return () => { active = false; };
  }, [publicPage]);

  async function signIn(event) {
    event.preventDefault();
    const key = event.currentTarget.elements.key.value.trim();
    setError("");
    setBusy(true);
    try {
      const res = await fetch("/api/session", { method: "POST", headers: { Authorization: "Bearer " + key } });
      if (res.ok) setMember(await res.json());
      else setError(res.status === 401 ? "Check your workspace key." : "Workspace unavailable.");
    } catch { setError("Cannot reach the workspace."); }
    finally { setBusy(false); }
  }

  if (publicPage) return children;
  if (!member) return <form className="page" onSubmit={signIn}>
    <h1>Open your workspace</h1>
    <p>Use your personal key to access your companies.</p>
    <div className="row"><label>Workspace key <input name="key" type="password" required autoComplete="current-password" /></label>
      <button disabled={busy}>Sign in</button></div>
    <p role="alert">{error}</p>
  </form>;
  const can = (...roles) => member.role === "individual" || roles.includes(member.role);
  return <Workspace.Provider value={{...member, can}}>
    <div className="row">
      <strong>{member.name}</strong>
      <span>{member.role === "individual" ? "Individual" : "Enterprise · " + member.role}</span>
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
