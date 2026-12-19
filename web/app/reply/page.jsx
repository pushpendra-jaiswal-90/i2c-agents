"use client";

import { useEffect, useState } from "react";
import { money } from "@/components/market";

async function reply(key, payload) {
  const res = await fetch("/api/reply", {
    method: payload ? "POST" : "GET", credentials: "omit", cache: "no-store",
    headers: { Authorization: "Bearer " + key, "Content-Type": "application/json" },
    body: payload ? JSON.stringify(payload) : undefined,
  });
  const data = await res.json();
  if (!res.ok) throw Error(data.message || "This link is unavailable.");
  return data;
}

export default function Reply() {
  const [data,setData] = useState(null);
  const [status,setStatus] = useState("promise");
  const [error,setError] = useState("");
  const [saving,setSaving] = useState(false);
  const [done,setDone] = useState(false);
  useEffect(() => {
    const key = location.hash.slice(1);
    reply(key).then(d=>setData({...d,key})).catch(e=>setError(e.message));
  },[]);
  async function submit(e) {
    e.preventDefault();
    const form = new FormData(e.currentTarget);
    setSaving(true);
    try {
      await reply(data.key,{status,promised:form.get("promised") || "",note:form.get("note").trim()});
      history.replaceState(null,"",location.pathname);
      setDone(true);
    } catch(e) {setError(e.message);}
    finally {setSaving(false);}
  }
  if (!data) return <div className="page">{error || "Checking invoice…"}</div>;
  return <div className="page" style={{maxWidth:660}}>
    <p className="muted">{data.firm} · Invoice {data.invoice}</p>
    {done ? <><h1>Thank you for the update</h1><p>The receivables team can now see your response. Payment confirmation still requires reconciliation.</p></> :
      <form onSubmit={submit}>
        <h1>When can we expect payment?</h1>
        <div className="kpi"><div className="kpi-label">Outstanding · Due {data.due}</div>
          <div className="kpi-value">{money(data.balance,data.currency)}</div></div>
        <div className="chips">
          {[["promise","Promise a date"],["paid","Already paid"],["dispute","Raise an issue"]].map(([v,label])=>
            <button type="button" key={v} aria-pressed={v===status} className={v===status?"chip on":"chip"} onClick={()=>setStatus(v)}>{label}</button>)}
        </div>
        {status==="promise" && <div className="row"><label>Expected payment date<input type="date" required name="promised" min={data.today}/></label></div>}
        <label>{status==="paid"?"Transfer reference or UTR":status==="dispute"?"What needs correcting?":"Note for the team (optional)"}
          <textarea key={status} name="note" required={status!=="promise"} maxLength={500} rows={4}/></label>
        <p className="muted">This sends an update only. No payment will be initiated. Please omit bank details and passwords.</p>
        {error && <p role="alert" className="note bad">{error}</p>}
        <button disabled={saving}>{saving?"Sending…":"Send update"}</button>
      </form>}
  </div>;
}
