"use client";

import { useCallback, useEffect, useState } from "react";
import { I2C } from "@/lib/api";

/** Load data from the API and reload it on demand. */
export function useLoad(load, deps) {
  const [state, setState] = useState({ loading: true, data: null, error: null });
  const reload = useCallback(() => {
    setState((s) => ({ ...s, loading: true }));
    return load().then(
      (data) => setState({ loading: false, data, error: null }),
      (error) => setState({ loading: false, data: null, error }),
    );
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, deps);
  useEffect(() => {
    reload();
  }, [reload]);
  return { ...state, reload };
}

/** Remembered between visits so approvers don't retype their name. */
export function useName(key) {
  const [name, setName] = useState("");
  useEffect(() => {
    setName(window.localStorage.getItem(key) || "");
  }, [key]);
  const update = (v) => {
    setName(v);
    window.localStorage.setItem(key, v);
  };
  return [name, update];
}

export function Money({ cents, currency, short }) {
  if (cents === null || cents === undefined) return <span className="muted">-</span>;
  return <span className="num">{short ? I2C.shortMoney(cents, currency) : I2C.formatMoney(cents, currency)}</span>;
}

export function Amounts({ list, short, empty = "None" }) {
  if (!list || list.length === 0) return <span className="muted">{empty}</span>;
  return (
    <span className="amounts">
      {list.map((a) => (
        <Money key={a.currency} cents={a.cents} currency={a.currency} short={short} />
      ))}
    </span>
  );
}

export function Badge({ status }) {
  return <span className={`badge ${I2C.statusTone(status)}`}>{I2C.statusLabel(status)}</span>;
}

export function ErrorNote({ error }) {
  if (!error) return null;
  return (
    <div className="note bad" role="alert">
      {error.message || String(error)}
      {error.code ? <span className="muted"> ({error.code})</span> : null}
    </div>
  );
}

export function Loading({ what = "Loading" }) {
  return <p className="muted">{what}…</p>;
}

/** Output of an agent run: the lines it printed, and the reason if it stopped. */
export function ActionLog({ result, onClose }) {
  if (!result) return null;
  return (
    <div className={`log ${result.ok ? "" : "failed"}`}>
      <div className="log-head">
        <strong>{result.ok ? "Done" : "Stopped"}</strong>
        {onClose ? (
          <button className="link" onClick={onClose}>
            Close
          </button>
        ) : null}
      </div>
      {result.error ? <div className="note bad">{result.error}</div> : null}
      {result.log.length > 0 ? <pre>{result.log.join("\n")}</pre> : null}
    </div>
  );
}

/** A button that runs an async action, shows it is busy, and reports the result. */
export function useAction() {
  const [busy, setBusy] = useState(null);
  const [result, setResult] = useState(null);
  const [error, setError] = useState(null);
  const run = async (label, fn, after) => {
    setBusy(label);
    setError(null);
    try {
      const r = await fn();
      if (r && Array.isArray(r.log)) setResult(r);
      if (after) await after(r);
      return r;
    } catch (e) {
      setError(e);
      return null;
    } finally {
      setBusy(null);
    }
  };
  return { busy, result, error, run, clear: () => { setResult(null); setError(null); } };
}

export function Kpi({ label, children, hint }) {
  return (
    <div className="kpi">
      <div className="kpi-label">{label}</div>
      <div className="kpi-value">{children}</div>
      {hint ? <div className="kpi-hint">{hint}</div> : null}
    </div>
  );
}

/** Rendered document (invoice, payment advice) in a sandboxed frame: no scripts, no access to this page. */
export function DocFrame({ html, title }) {
  return <iframe className="doc" title={title} sandbox="" srcDoc={html} />;
}

/** Save a rendered document to disk (to print or send). Never opened in this page's origin: templates are tenant-authored. */
export function DownloadHtml({ html, name }) {
  const save = () => {
    const url = URL.createObjectURL(new Blob([html], { type: "text/html" }));
    const a = document.createElement("a");
    a.href = url;
    a.download = name;
    a.click();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  };
  return (
    <button className="secondary" onClick={save}>
      Download HTML
    </button>
  );
}

export function Drawer({ title, onClose, children }) {
  useEffect(() => {
    const esc = (e) => e.key === "Escape" && onClose();
    window.addEventListener("keydown", esc);
    return () => window.removeEventListener("keydown", esc);
  }, [onClose]);
  return (
    <div className="drawer-wrap" onClick={onClose}>
      <aside className="drawer" onClick={(e) => e.stopPropagation()} aria-label={title}>
        <div className="drawer-head">
          <h2>{title}</h2>
          <button className="link" onClick={onClose} aria-label="Close">
            Close
          </button>
        </div>
        {children}
      </aside>
    </div>
  );
}

/** Risk band with its score, e.g. "High 0.97". */
export function Band({ band, score }) {
  if (!band) return <span className="muted small">not scored</span>;
  return (
    <span className={`badge ${I2C.statusTone(band)}`} title={`score ${score?.toFixed(3)}`}>
      {I2C.statusLabel(band)} <span className="score">{score?.toFixed(2)}</span>
    </span>
  );
}
