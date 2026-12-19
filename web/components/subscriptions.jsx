"use client";

import { useWorkspace } from "@/components/workspace";

export function Offers({only}) {
  const {modules=[],checkout={},role}=useWorkspace();
  const owner=["individual","owner","partner"].includes(role);
  return <div className="cards">
    {["ar","ap"].filter(id=>!modules.includes(id) && (!only || only===id)).map(id=>
      <section className="card" key={id}>
        <strong>{id==="ar"?"Receivables (AR)":"Payables (AP)"}</strong>
        <p>{id==="ar"?"Invoice customers, follow up on collections and finance receivables.":"Manage supplier bills, approvals, payment runs and financing."}</p>
        {owner && checkout[id] ? <a className="button" href={checkout[id]} rel="noopener noreferrer">Subscribe to {id.toUpperCase()}</a> :
          <p className="muted">{owner?"Contact billing":"Ask your workspace owner"} to activate {id.toUpperCase()}.</p>}
      </section>)}
  </div>;
}
