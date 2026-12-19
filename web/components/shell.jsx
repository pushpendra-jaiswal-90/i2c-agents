"use client";

import Link from "next/link";
import { useEffect, useState } from "react";
import { usePathname } from "next/navigation";

const THEMES = [["matte", "Matte"], ["white", "White"]];
const COOKIE = "i2c-theme";

/** Matte (dark navy) or White. Kept in a cookie so the server renders the right theme on the first paint. */
export function ThemeSwitch({ initial }) {
  const [theme, setTheme] = useState(initial);
  const choose = (t) => {
    setTheme(t);
    document.documentElement.dataset.theme = t;
    document.cookie = `${COOKIE}=${t}; path=/; max-age=31536000; samesite=lax`;
  };
  return (
    <div className="theme-switch" role="group" aria-label="Theme">
      {THEMES.map(([id, label]) => (
        <button key={id} type="button" aria-pressed={theme === id} onClick={() => choose(id)}>{label}</button>
      ))}
    </div>
  );
}

/** Green "Live" while the API answers /api/health; red "Offline" when it does not. Checked every 20 seconds. */
export function LiveBadge() {
  const [state, setState] = useState("checking");
  useEffect(() => {
    let alive = true;
    const check = () =>
      fetch("/api/health", { cache: "no-store" })
        .then((r) => alive && setState(r.ok ? "live" : "off"))
        .catch(() => alive && setState("off"));
    check();
    const id = setInterval(check, 20_000);
    return () => { alive = false; clearInterval(id); };
  }, []);
  const label = state === "live" ? "Live" : state === "off" ? "Offline" : "Checking";
  return (
    <span className={`live ${state === "live" ? "" : state}`} role="status" title={state === "off" ? "The API is not answering" : "The API is answering"}>
      <span className="dot" aria-hidden="true" />{label}
    </span>
  );
}

function area(path) {
  if (path.startsWith("/admin")) return ["Admin console", null];
  const t = path.match(/^\/t\/([^/]+)/);
  if (t) return ["Operations console", decodeURIComponent(t[1])];
  if (path.startsWith("/onboard")) return ["Onboarding", null];
  if (path.startsWith("/pay") || path === "/reply" || path === "/quote") return ["Customer page", null];
  return ["Operations console", null];
}

export function TopBar({ theme }) {
  const path = usePathname();
  const [title, sub] = area(path);
  return (
    <header className="top">
      <div className="top-title">{title}{sub ? <span> · {sub}</span> : null}</div>
      <div className="top-end">
        <Link href="/" className="top-link">Companies</Link>
        <Link href="/admin" className="top-link">Admin</Link>
        <ThemeSwitch initial={theme} />
        <LiveBadge />
      </div>
    </header>
  );
}

export function BrandMark() {
  return (
    <svg className="brand-mark" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <path d="M4 7h11a4 4 0 0 1 0 8H9" />
      <path d="M7 12 4 15l3 3" />
      <circle cx="19" cy="5" r="1.6" fill="currentColor" stroke="none" />
    </svg>
  );
}

/** Sidebar links on pages outside a company or the admin area (those render their own section nav). */
export function SideNav() {
  const path = usePathname();
  if (path.startsWith("/t/") || path.startsWith("/admin") || path.startsWith("/pay") || path === "/reply" || path === "/quote") return null;
  const links = [["/", "Companies"], ["/onboard", "Onboard a company"], ["/admin", "Admin"]];
  return (
    <nav className="tabs" aria-label="Console">
      <span className="tenant-chip">Workspace</span>
      {links.map(([href, label]) => {
        const active = href === "/" ? path === "/" : path.startsWith(href);
        return <Link key={href} href={href} className={active ? "tab active" : "tab"} aria-current={active ? "page" : undefined}>{label}</Link>;
      })}
    </nav>
  );
}
