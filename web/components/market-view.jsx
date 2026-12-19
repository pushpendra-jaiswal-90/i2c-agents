"use client";

import { useState } from "react";
import { useParams } from "next/navigation";
import { I2C } from "@/lib/api";
import { useWorkspace } from "@/components/workspace";
import { Drawer, ErrorNote, Kpi, Loading, useAction, useLoad } from "@/components/ui";
import { products, terms, money } from "@/components/market";

export default function Marketplace({ap=false}) {
  const { tenant } = useParams();
  const [kind, setKind] = useState(ap?"ap":"ar");
  return <div className="page">
    <div className="page-head"><div><h1>{ap?"AP financing":"AR marketplace"}</h1>
      <p className="muted">{ap?"Compare early payment and refinancing offers for supplier bills.":"Compare invoice purchase offers and find receivables providers."}</p></div></div>
    <div className="chips">
      {Object.entries(ap ? {ap:products.ap,refinance:products.refinance} : {ar:products.ar,services:"AR services"}).map(([id,label]) =>
        <button key={id} className={kind===id ? "chip on" : "chip"} aria-pressed={kind===id} onClick={() => setKind(id)}>{label}</button>)}
    </div>
    {kind==="services" ? <Services key={tenant} tenant={tenant}/> : <Financing key={tenant+":"+kind} tenant={tenant} kind={kind}/>}
  </div>;
}

function Financing({ tenant, kind }) {
  const { can } = useWorkspace();
  const [query,setQuery] = useState("");
  const [opened,setOpened] = useState("");
  const assets = useLoad(() => I2C.marketAssets(tenant,kind,query), [tenant,kind,query]);
  const market = useLoad(() => I2C.market(tenant), [tenant]);
  const act = useAction();
  const rows = (market.data || []).filter(l => l.kind===kind);
  const current = rows.find(l => l.id===opened);
  const reload = () => Promise.all([market.reload(),assets.reload()]);
  const list = a => act.run("list", () => I2C.publishListing(tenant,kind,a.ref,a.balance), async result => {
    await reload(); setOpened(result.id);
  });
  return <>
    <p>{terms[kind]}</p>
    <div className="kpis">
      <Kpi label="Open listings">{rows.filter(l=>l.status==="open").length}</Kpi>
      <Kpi label="Active quotes">{rows.filter(l=>l.status==="open").flatMap(l=>l.offers).filter(o=>o.amount && !o.expired).length}</Kpi>
      <Kpi label="Offers selected">{rows.filter(l=>l.status==="selected").length}</Kpi>
    </div>
    <ErrorNote error={act.error || market.error || assets.error}/>
    <div className="row"><h2>Listings</h2><button className="link" onClick={reload}>Refresh offers</button></div>
    {market.loading && !market.data ? <Loading/> : rows.length===0 ? <p className="muted">No listings yet. An operator or individual owner can list a balance below.</p> :
      <div style={{overflowX:"auto"}}><table><thead><tr><th>Reference</th><th>Due</th><th>Balance</th><th>Quotes</th><th>Status</th><th/></tr></thead>
        <tbody>{rows.map(l=><tr key={l.id}>
          <td>{l.asset.ref}<div className="muted">{l.asset.party}</div></td><td>{l.asset.due}</td>
          <td>{money(l.asset.balance,l.asset.currency)}</td><td>{l.offers.filter(o=>o.amount).length} of {l.offers.length}</td>
          <td><span className={"badge "+(l.status==="stale"?"warn":l.status==="selected"?"good":"neutral")}>{l.status}</span></td>
          <td><button className="link" onClick={()=>setOpened(l.id)}>View offers</button></td>
        </tr>)}</tbody></table></div>}
    <h2>Eligible {kind==="ar"?"invoices":"bills"}</h2>
    <form className="row" onSubmit={e=>{e.preventDefault();setQuery(e.currentTarget.elements.search.value.trim());}}>
      <input name="search" aria-label="Search eligible balances" placeholder="Reference or company" />
      <button className="secondary">Search</button>
    </form>
    <p className="muted small">{kind==="ar"?"Open invoices before maturity.":"Approved, verified supplier bills outside active payment runs. A bill can have only one active listing across AP financing and refinancing."} Showing up to 100 matches.</p>
    {assets.loading ? <Loading/> : !assets.data?.length ? <p>No eligible balances found.</p> :
      <div style={{overflowX:"auto"}}><table><thead><tr><th>Reference</th><th>{kind==="ar"?"Customer":"Supplier"}</th><th>Due</th><th>Open balance</th><th/></tr></thead>
        <tbody>{assets.data.map(a=><tr key={a.ref}><td>{a.ref}</td><td>{a.party}</td><td>{a.due}</td><td>{money(a.balance,a.currency)}</td>
          <td>{can("operator") && <button disabled={!!act.busy} onClick={()=>list(a)}>List privately</button>}</td></tr>)}</tbody></table></div>}
    {current && <Offers key={current.id} tenant={tenant} listing={current} reload={reload} close={()=>setOpened("")}/>}
  </>;
}

function Offers({tenant,listing:l,reload,close}) {
  const { can } = useWorkspace();
  const [link,setLink] = useState("");
  const [choice,setChoice] = useState("");
  const act = useAction();
  const a = l.asset;
  const fmt = n=>money(n,a.currency);
  const refinance = l.kind==="refinance";
  const sorted = [...l.offers].sort((x,y)=>Number(!x.amount || x.expired)-Number(!y.amount || y.expired) ||
    (refinance ? x.amount-y.amount : y.amount-x.amount));
  const invite = async e=>{
    e.preventDefault();
    const form=e.currentTarget;
    const result=await act.run("invite",()=>I2C.inviteFunder(tenant,l.id,form.elements.funder.value),reload);
    if (result) { setLink(location.origin+"/quote#"+result.id); form.reset(); }
  };
  return <Drawer title={a.ref+" · "+products[l.kind]} onClose={close}>
    <h2>{fmt(a.balance)}</h2><p>{a.party} · Due {a.due}</p>
    <p className="muted">Selection records a preference only. It does not assign the receivable, initiate a payment or change your ledger.</p>
    {l.status==="stale" && <p className="note bad">The balance or eligibility changed. Withdraw this listing before requesting new quotes.</p>}
    {l.status==="open" && can("operator") && <>
      <form className="row" onSubmit={invite}><label>Funder name<input name="funder" required maxLength={100}/></label>
        <button disabled={!!act.busy}>Create invitation</button></form>
      {link && <div className="note good">
        <label>Private quote link<input readOnly value={link} onFocus={e=>e.target.select()}/></label>
        Share securely with this funder only. Anyone with the link can submit one offer within seven days. Save it before closing.
      </div>}
    </>}
    <div className="row"><h2>Offers</h2><button className="link" onClick={reload}>Refresh</button></div>
    <ErrorNote error={act.error}/>
    {!sorted.length && <p className="muted">No funders invited yet.</p>}
    {sorted.map(o=><section key={o.id} className="kpi" style={{marginBottom:12}}>
      <strong>{o.funder}</strong> {l.selected===o.id && <span className="badge good">Selected</span>}
      {o.amount ? <>
        <div className="kpi-value">{fmt(o.amount)} {refinance?"repayment":"net proceeds"}</div>
        <p>{refinance?"Cost":"Discount"} {fmt(Math.abs(a.balance-o.amount))} · {refinance && "Repay "+o.repayment+" · "}Valid through {o.validThrough}</p>
      </> : <p className="muted">{l.status==="open"?"Awaiting quote":"Invitation closed"}</p>}
      {o.expired && <span className="badge warn">Expired</span>}
      {!!o.amount && !o.expired && l.status==="open" && can("approver") &&
        (choice===o.id ? <div className="row"><button disabled={!!act.busy} onClick={()=>act.run("select",()=>I2C.selectOffer(tenant,l.id,o.id),reload)}>Confirm selection</button>
          <button className="link" onClick={()=>setChoice("")}>Cancel</button></div>
        : <button className="secondary" onClick={()=>setChoice(o.id)}>Select offer</button>)}
    </section>)}
    {l.status!=="selected" && can("operator") && <button disabled={!!act.busy} className="secondary"
      onClick={()=>{if(window.confirm("Withdraw this listing and close all invitations?")) act.run("withdraw",()=>I2C.withdrawListing(tenant,l.id),reload);}}>Withdraw listing</button>}
  </Drawer>;
}

const categories=["CA","Collections","Reconciliation","Disputes"];
function Services({tenant}) {
  const { can } = useWorkspace();
  const entries=useLoad(()=>I2C.services(tenant),[tenant]);
  const [category,setCategory]=useState("");
  const [search,setSearch]=useState("");
  const act=useAction();
  const rows=(entries.data||[]).filter(r=>(!category || r.profile.category===category) && r.profile.provider.toLowerCase().includes(search.toLowerCase()));
  const update=(id,op)=>act.run(op,()=>I2C.updateService(tenant,id,op),entries.reload);
  async function add(e) {
    e.preventDefault();
    const form=e.currentTarget;
    const f=new FormData(form);
    if (await act.run("add",()=>I2C.addService(tenant,f.get("provider"),f.get("category"),f.get("contact"),f.get("pricing")),entries.reload)) {
      form.reset();setSearch("");setCategory("");
    }
  }
  return <>
    <h2>Service providers</h2>
    <p className="muted">Your company’s private directory. Compare fees, shortlist providers and use their contact details to request a proposal.</p>
    {can("manager") && <details><summary>Add a provider</summary><form className="row" onSubmit={add}>
      <label>Provider<input name="provider" required maxLength={180}/></label>
      <label>Service<select name="category">{categories.map(c=><option key={c}>{c}</option>)}</select></label>
      <label>Contact<input name="contact" placeholder="Email or phone" required maxLength={180}/></label>
      <label>Fees<input name="pricing" placeholder="Rate or fee structure" required maxLength={180}/></label>
      <button disabled={!!act.busy}>Add provider</button>
    </form></details>}
    <div className="row"><input aria-label="Find a provider" placeholder="Find a provider" value={search} onChange={e=>setSearch(e.target.value)}/>
      <select aria-label="Service" value={category} onChange={e=>setCategory(e.target.value)}><option value="">All services</option>{categories.map(c=><option key={c}>{c}</option>)}</select></div>
    <ErrorNote error={entries.error||act.error}/>
    {entries.loading ? <Loading/> : !rows.length ? <p>No matching providers. An owner or manager can add a provider.</p> :
      <div className="cards">{rows.map(({id,profile:p,shortlisted})=><div className="card" key={id}>
        <span className="badge neutral">{p.category}</span> {shortlisted && <span className="badge good">Shortlisted</span>}
        <h2>{p.provider}</h2><p>{p.pricing}</p><p>{p.contact}</p>
        <div className="row">{can("operator") && <button disabled={!!act.busy} onClick={()=>update(id,shortlisted?"unsave":"save")}>{shortlisted?"Unsave":"Shortlist"}</button>}
          {can("manager") && <button className="link" disabled={!!act.busy} onClick={()=>{if(window.confirm("Remove this provider?")) update(id,"remove");}}>Remove</button>}</div>
      </div>)}</div>}
  </>;
}
