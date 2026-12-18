"use client";

import Link from "next/link";
import { createContext, useContext, useEffect, useState } from "react";
import { usePathname } from "next/navigation";
import { I2C } from "@/lib/api";

const tabs = [
  ["", "Overview"],
  ["/trace", "Audit trail"],
  ["/agents", "Agents and policy"],
  ["/approvals", "Approvals"],
  ["/synthetic", "Synthetic data"],
];
const key = "i2c-admin-token";
const AdminCtx = createContext({ signOut: () => {} });
export const useAdmin = () => useContext(AdminCtx);

/** Every admin page sits behind the admin token (ADMIN_TOKEN on the API service). It lives in this tab only. */
export default function AdminLayout({ children }) {
  const path = usePathname();
  const [state, setState] = useState("checking"); // checking | locked | open
  const [token, setToken] = useState("");
  const [error, setError] = useState(null);

  const tryToken = async (t) => {
    I2C.setAdminToken(t);
    try {
      await I2C.adminHealth();
      window.sessionStorage.setItem(key, t);
      setError(null);
      setState("open");
    } catch (e) {
      I2C.setAdminToken("");
      window.sessionStorage.removeItem(key);
      setError(e);
      setState("locked");
    }
  };
  useEffect(() => {
    const saved = window.sessionStorage.getItem(key);
    if (saved) tryToken(saved);
    else setState("locked");
  }, []);
  const signOut = () => {
    I2C.setAdminToken("");
    window.sessionStorage.removeItem(key);
    setToken("");
    setState("locked");
  };

  if (state !== "open") {
    return (
      <div className="page narrow">
        <h1>Admin</h1>
        <p className="muted">Cross-tenant view of services, agents, policy and the audit trail. Type the admin token set on the API service (ADMIN_TOKEN).</p>
        {error ? (
          <div className="note bad" role="alert">
            {error.code === "admin_disabled" ? "The admin console is off: set ADMIN_TOKEN on the API service and restart it." : error.message}
          </div>
        ) : null}
        <form className="row" onSubmit={(e) => { e.preventDefault(); setState("checking"); tryToken(token.trim()); }}>
          <label>Admin token
            <input type="password" autoComplete="off" value={token} onChange={(e) => setToken(e.target.value)} autoFocus />
          </label>
          <button type="submit" disabled={!token.trim() || state === "checking"}>{state === "checking" ? "Checking…" : "Open admin"}</button>
        </form>
      </div>
    );
  }
  return (
    <AdminCtx.Provider value={{ signOut }}>
      <nav className="tabs" aria-label="Admin sections">
        <span className="tenant-chip admin">admin</span>
        {tabs.map(([href, label]) => {
          const target = "/admin" + href;
          const active = href === "" ? path === "/admin" : path.startsWith(target);
          return (
            <Link key={href} href={target} className={active ? "tab active" : "tab"} aria-current={active ? "page" : undefined}>{label}</Link>
          );
        })}
        <button className="link tabs-end" onClick={signOut}>Lock</button>
      </nav>
      {children}
    </AdminCtx.Provider>
  );
}
