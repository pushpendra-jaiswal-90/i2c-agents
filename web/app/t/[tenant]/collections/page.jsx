"use client";
import Original from "@/components/original";

import Link from "next/link";
import { useState } from "react";
import { useParams } from "next/navigation";
import { I2C } from "@/lib/api";
import { useWorkspace } from "@/components/workspace";
import { Drawer, ErrorNote, Kpi, Loading, Money, Band, useAction, useLoad } from "@/components/ui";
import { DecisionCard } from "@/components/risk";
import { money } from "@/components/market";
import {VoiceProfile,Clone,tones,languages} from "@/components/voice-profile";
import Memo from "@/components/memo";

const labels={missed:"Missed promise",dispute:"Disputed",paid:"Payment reported",promise:"Promised",overdue:"Overdue",upcoming:"Upcoming",settled:"Paid history"};
const channels={email:"Email",whatsapp:"WhatsApp",voice:"WhatsApp voice memo"};
const stages={prepared:"Prepared",confirmed:"Marked sent",accepted:"Email accepted",sending:"Submitting email",unknown:"Check email provider",rejected:"Email rejected"};

export default function Collections() {
  const {tenant}=useParams();
  return <Board key={tenant} tenant={tenant}/>;
}

function useOutreach() {
  const {role,has}=useWorkspace();
  return role!=="manager" && (["individual","operator"].includes(role) || has("collections.work"));
}

function Board({tenant}) {
  const outreach=useOutreach();
  const [voice,setVoice]=useState(false);
  const [query,setQuery]=useState({q:"",status:"",offset:0});
  const [invoice,setInvoice]=useState(() => typeof window === "undefined" ? "" : new URLSearchParams(window.location.search).get("invoice") || "");
  const board=useLoad(()=>I2C.collections(tenant,query),[tenant,query]);
  const d=board.data;
  const row=d?.rows.find(r=>r.invoice===invoice);
  const filter=change=>setQuery({...query,offset:0,...change});
  return <div className="page wide">
    <div className="page-head"><div><h1>Collections</h1>
      <p className="muted">Track payment commitments, contact accounts payable and check the next order before extending credit.</p></div>
      {outreach && <button onClick={()=>setVoice(true)}>My voice</button>}
      {voice && <Drawer title="My voice" onClose={()=>setVoice(false)}><VoiceProfile tenant={tenant}/></Drawer>}
      <button className="secondary" disabled={board.loading} onClick={board.reload}>Refresh</button></div>
    <ErrorNote error={board.error}/>
    {board.loading && !d && <Loading/>}
    {d && <>
      <div className="kpis">
        <Kpi label="Overdue invoices">{d.overdue}</Kpi>
        <Kpi label="Missed promises">{d.missed}</Kpi>
        <Kpi label="Disputes">{d.disputes}</Kpi>
        <Kpi label="Paid on time · last 90 days" hint={d.paid90+" invoices paid"}>{d.paid90?Math.round(100*(d.paid90-d.late90)/d.paid90)+"%":"—"}</Kpi>
        <Kpi label="AP replies · last 90 days" hint="Replies / reminders sent or acknowledged">{d.replies90} / {d.contacted90}</Kpi>
      </div>
      <details className="kpi" style={{marginTop:12}}>
        <summary>Payment timing over the last 90 days</summary>
        <div className="kpis" style={{marginTop:12}}>
          {d.periods.map(p=><div key={p.start}>
            <strong>{p.start} – {p.end}</strong>
            <p>{p.paid ? p.onTime+" of "+p.paid+" paid on time" : "No paid invoices"}</p>
            {p.paid>0 && <progress value={p.onTime} max={p.paid} aria-label={"On time through "+p.end} style={{width:"100%"}}/>}
          </div>)}
        </div>
      </details>
      <div className="chips">
        {Object.entries({"":"All open",late:"Past due",...labels}).map(([id,label])=>
          <button key={id} aria-pressed={query.status===id} className={query.status===id?"chip on":"chip"} onClick={()=>filter({status:id})}>{label}</button>)}
      </div>
      <form className="row" onSubmit={e=>{e.preventDefault();filter({q:e.currentTarget.elements.search.value.trim()});}}>
        <input aria-label="Find an invoice" name="search" placeholder="Customer or invoice"/>
        <button className="secondary">Find</button><span className="muted">{d.total} matches</span>
      </form>
      {d.rows.length===0?<p>No invoices match this view.</p>:<div style={{overflowX:"auto"}}><table>
        <thead><tr><th>Customer / invoice</th><th>Open</th><th>Due date</th><th>AP response</th><th>Last contact</th><th>Next reminder</th><th>Credit risk</th><th/></tr></thead>
        <tbody>{d.rows.map(r=><tr key={r.invoice}>
          <td><Link href={`/t/${tenant}/customers/${encodeURIComponent(r.contact.customer)}`}>{r.customerName}</Link><div className="mono">{r.invoice} · <Original kind="invoices" id={r.invoice} /></div></td>
          <td><Money cents={r.balance} currency={r.currency}/></td>
          <td>{r.due}{r.balance>0 && r.late>0 && <div className="muted">{r.late} days overdue</div>}</td>
          <td><span className={"badge "+(["missed","dispute"].includes(r.status)?"bad":r.status==="overdue"?"warn":"neutral")}>{labels[r.status]}</span>
            {r.balance>0 && r.promised && <div>{r.promised}</div>}</td>
          <td>{r.lastContact || "—"}</td><td>{r.balance>0 ? r.plan.pause || tones[r.plan.level]+" · #"+(r.plan.count+1) : "—"}</td><td><Band band={r.credit}/></td>
          <td><button className="link" onClick={()=>setInvoice(r.invoice)}>{r.balance?"Review & contact":"View history"}</button></td>
        </tr>)}</tbody></table></div>}
      <div className="row"><button className="secondary" disabled={query.offset===0} onClick={()=>filter({offset:query.offset-50})}>Previous</button>
        <button className="secondary" disabled={query.offset+50>=d.total} onClick={()=>filter({offset:query.offset+50})}>Next</button></div>
      {row && <Review key={invoice} tenant={tenant} row={row} board={board} close={()=>setInvoice("")}/>}
    </>}
  </div>;
}

function Review({tenant,row:r,board,close}) {
  const outreach=useOutreach();
  const {role}=useWorkspace();
  const [reason,setReason]=useState("");
  const allowed=outreach && r.balance>0 && !r.plan.pause;
  const [tab,setTab]=useState("history");
  const trail=useLoad(()=>I2C.trail(tenant,r.invoice),[tenant,r.invoice]);
  const reload=()=>Promise.all([trail.reload(),board.reload()]);
  const act=useAction();
  return <Drawer title={r.customerName+" · "+r.invoice} onClose={close}>
    <h2>{r.balance?money(r.balance,r.currency)+" outstanding":"Paid in full"}</h2>
    <p>Due {r.due} · {labels[r.status]} {r.promised}</p>
    {r.balance>0 && <>
      <p>{r.plan.count} completed follow-ups · {r.plan.broken} missed promises · {r.plan.reason}</p>
      {r.plan.pause && <p className="note">{r.plan.pause}</p>}
      {r.plan.review && (["individual","owner","manager","partner","ar_manager"].includes(role)?
        <form onSubmit={e=>{e.preventDefault();act.run("review",()=>I2C.reviewReminder(tenant,r.invoice,r.balance,r.plan.count,reason),reload);}}>
          <label>Review outcome<input required minLength={5} maxLength={300} value={reason} onChange={e=>setReason(e.target.value)}/></label>
          <button disabled={!!act.busy}>Approve next reminder</button>
        </form>:<p>Awaiting manager review.</p>)}
    </>}
    {r.status==="paid" && <p className="note good">AP reported payment. Reconcile the reference before following up.</p>}
    {r.status==="dispute" && <p className="note bad">Review the issue below before requesting payment.</p>}
    <div className="chips">
      {Object.entries({history:"Contact history",...(allowed?{contact:"Contact AP"}:{}),risk:"Next order risk"}).map(([id,label])=>
        <button key={id} className={tab===id?"chip on":"chip"} onClick={()=>setTab(id)}>{label}</button>)}
    </div>
    {tab==="risk" && <Risk tenant={tenant} row={r} currency={board.data.currency}/>}
    {tab==="contact" && allowed && <Contact key={[r.invoice,r.balance,r.plan.count,r.plan.level].join(":")} tenant={tenant} row={r} board={board} reload={reload} done={()=>setTab("history")}/>}
    {(tab==="history" || (tab==="contact" && !allowed)) && <>
      <div className="row"><button className="link" onClick={reload}>Refresh updates</button></div>
      <ErrorNote error={trail.error || act.error}/>
      {trail.loading && <Loading/>}
      {trail.data?.length===0 && <p>No reminders yet.</p>}
      {trail.data?.map(e=><section key={e.id} className="kpi" style={{marginBottom:10}}>
        <strong>{channels[e.channel]} · {stages[e.state]} {e.level>0 && " · "+tones[e.level]}</strong>
        <div className="muted">{e.actor} · Created {e.created} UTC</div>
        {e.response ? <><h3>{labels[e.response]} {e.promised}</h3><p style={{overflowWrap:"anywhere"}}>{e.note}</p>
          <p className="muted">AP link response · {e.responded} UTC · Unverified</p></> :
          e.active ? outreach && <button className="link" disabled={!!act.busy} onClick={()=>act.run("revoke",()=>I2C.reminderAction(tenant,"revoke",e.id,"","",""),reload)}>Disable reply link</button>
          : <p className="muted">Reply link closed</p>}
      </section>)}
    </>}
  </Drawer>;
}

function Risk({tenant,row,currency}) {
  const [amount,setAmount]=useState("");
  const [result,setResult]=useState(null);
  const act=useAction();
  return <>
    <h2>Customer credit check</h2>
    <p>Open invoices with missed promises <strong>{row.overduePromises}</strong> · Disputes <strong>{row.disputes}</strong></p>
    {(row.overduePromises>0 || row.disputes>0) && <p className="note bad">Review these exceptions before releasing new credit. AP replies are separate from the financial score.</p>}
    <form className="row" onSubmit={e=>{e.preventDefault();act.run("check",()=>I2C.checkOrder(tenant,row.contact.customer,amount),setResult);}}>
      <label>Next order ({currency})<input required inputMode="decimal" value={amount} onChange={e=>{setAmount(e.target.value);setResult(null);}} disabled={!!act.busy}/></label>
      <button disabled={!!act.busy}>Assess risk</button>
    </form>
    <p className="muted">Uses live balances, pending orders and payment history. No order is created.</p>
    <ErrorNote error={act.error}/><DecisionCard d={result} currency={currency}/>
  </>;
}

const requests={
  English:["Just checking in. Is there anything you need from us?", "When convenient, could you share the expected payment date?", "Please confirm the payment date.", "Please confirm a payment date today or let us know what’s holding it up.", "Please send a firm payment plan today, including dates and amounts."],
  Hindi:["बस पूछना था कि हमारी तरफ़ से कुछ चाहिए क्या?", "जब समय मिले, क्या आप बता सकते हैं कि भुगतान कब तक हो पाएगा?", "कृपया भुगतान की तारीख बताएं।", "कृपया आज भुगतान की तारीख बताएं या देरी की वजह साझा करें।", "कृपया आज ही तारीख और राशि के साथ भुगतान की निश्चित योजना भेजें।"],
  Hinglish:["Bas poochna tha, hamari taraf se kuch chahiye kya?", "Jab time mile, bata sakte hain payment kab tak ho paayegi?", "Please payment ki date confirm kar dein.", "Aaj payment ki date confirm kar dein ya koi dikkat hai toh bata dein.", "Please aaj hi dates aur amounts ke saath payment plan confirm kar dein."]
};
function draft(r,firm,language,level) {
  const name=r.contact.contact || "";
  const details=[firm,r.invoice,money(r.balance,r.currency),r.due].join(" · ");
  const thanks={English:"Thanks for the partial payment.",Hindi:"आंशिक भुगतान के लिए धन्यवाद।",Hinglish:"Partial payment ke liye shukriya."};
  const greeting={English:"Hi",Hindi:"नमस्ते",Hinglish:"Namaste"};
  return [greeting[language]+(name?" "+name:"")+",",r.plan.partial && thanks[language],details,requests[language][level-1]].filter(Boolean).join("\n");
}

function Contact({tenant,row:r,board,reload,done}) {
  const [editing,setEditing]=useState(!r.contact.email && !r.contact.phone);
  const [level,setLevel]=useState(r.plan.level);
  const [channel,setChannel]=useState(r.contact.whatsappOk?r.plan.channel:"email");
  const profile=useLoad(()=>I2C.voiceStatus(tenant),[tenant]);
  const [language,setLanguage]=useState("English");
  const [message,setMessage]=useState(()=>draft(r,board.data.firm,"English",level));
  const [link,setLink]=useState(null);
  const [opened,setOpened]=useState(false);
  const act=useAction();
  const c=r.contact;
  async function save(e) {
    e.preventDefault();
    const f=new FormData(e.currentTarget);
    await act.run("contact",()=>I2C.saveContact(tenant,c.customer,f.get("person").trim(),f.get("email").trim(),
      f.get("phone").replace(/[\s()-]/g,""),f.has("consent")),async()=>{
        await reload();setEditing(false);setMessage(draft({...r,contact:{...c,contact:f.get("person").trim()}},board.data.firm,language,level));
      });
  }
  if(editing) return <form onSubmit={save}>
    <h2>AP contact for {r.customerName}</h2>
    <p className="muted">Saving changes closes outstanding reply links for this customer.</p>
    <div className="row">
      <label>Contact name<input name="person" defaultValue={c.contact} maxLength={80}/></label>
      <label>Email<input name="email" type="email" defaultValue={c.email}/></label>
      <label>WhatsApp number<input name="phone" type="tel" onChange={e=>{e.target.form.elements.consent.checked=false;}} defaultValue={c.phone} placeholder="+91…"/></label>
    </div>
    <label className="check"><input type="checkbox" name="consent" defaultChecked={c.whatsappOk}/> This contact agreed to WhatsApp reminders</label>
    <ErrorNote error={act.error}/><button disabled={!!act.busy}>Save contact</button>
  </form>;
  const url=link && (link.base || location.origin)+"/reply#"+link.key;
  const text=message+"\n\n"+url;
  const email=channel==="email";
  const ready=email?!!c.email:c.whatsappOk && !!c.phone;
  const subject="Payment update for invoice "+r.invoice;
  const href=email?"mailto:"+encodeURIComponent(c.email)+"?subject="+encodeURIComponent(subject)+"&body="+encodeURIComponent(text)
    :"https://wa.me/"+c.phone.slice(1)+"?text="+encodeURIComponent(text);
  const finish=op=>act.run(op,()=>I2C.reminderAction(tenant,op,link.id,link.key,message,c.email),async()=>{await reload();done();});
  return <>
    <div className="row"><strong>{c.contact || "Accounts payable"}</strong>{c.email} {c.phone}
      {!link && <button className="link" onClick={()=>setEditing(true)}>Edit contact</button>}</div>
    <div className="row">
      <label>Channel<select value={channel} disabled={!!link || !!act.busy} onChange={e=>setChannel(e.target.value)}>
        {Object.entries(channels).map(([id,title])=><option key={id} value={id}>{title}</option>)}</select></label>
      <label>Language<select disabled={!!link || !!act.busy} value={language} onChange={e=>{setLanguage(e.target.value);setMessage(draft(r,board.data.firm,e.target.value,level));}}>
        {languages.map(l=><option key={l}>{l}</option>)}</select></label>
      <label>Tone<select disabled={!!link || !!act.busy} value={level} onChange={e=>{const n=Number(e.target.value);setLevel(n);setMessage(draft(r,board.data.firm,language,n));}}>
        {tones.slice(1,r.plan.level+1).map((t,i)=><option value={i+1} key={t}>{t}{i+1===r.plan.level?" (suggested)":""}</option>)}</select></label>
    </div>
    <label>{channel==="voice"?"Accompanying WhatsApp text":"Message"}<textarea rows={5} maxLength={2000} value={message} onChange={e=>setMessage(e.target.value)}/></label>
    <p className="muted">A private link lets AP respond once within 14 days. Anyone with the link can view this invoice balance and reply. Check the recipient before sharing.</p>
    {!ready && <p className="note bad">{email?"Save an email address first.":"Add a number and confirm WhatsApp permission first."}</p>}
    <ErrorNote error={act.error}/>
    {!link ? <button disabled={!ready || !!act.busy || !message.trim()} onClick={()=>act.run("prepare",()=>I2C.prepareReminder(tenant,r.invoice,channel,r.balance,level),async v=>{setLink(v);await reload();})}>Prepare private reminder</button> :
      <>
        <label>AP reply link<input readOnly value={url} onFocus={e=>e.target.select()}/></label>
        {!link.base && <p className="muted">The link uses this console’s address. Localhost links only work on this computer.</p>}
        {channel==="voice" && ready && <>
          {profile.data?.enrolled && profile.data.configured && <Clone tenant={tenant} invoice={r.invoice} language={language} level={level} text={text} phone={c.phone}/>}
          <h3>Record manually</h3><Memo text={text} phone={c.phone}/>
        </>}
        <div className="row">
          {email && board.data.emailReady && <button disabled={!message.trim() || !!act.busy} onClick={()=>{if(window.confirm("Send email to "+c.email+"?"))finish("email");}}>Send email</button>}
          <a className="button" target="_blank" rel="noopener noreferrer" href={href} onClick={()=>setOpened(true)}>{email?"Open email app":"Open WhatsApp"}</a>
          {(opened || channel==="voice") && <button className="secondary" disabled={!!act.busy} onClick={()=>finish("confirm")}>I sent it</button>}
          <button className="link" disabled={!!act.busy} onClick={()=>finish("revoke")}>Cancel and disable link</button>
        </div>
        <p className="muted small">After sending through another app, use “I sent it” to update the contact history.</p>
      </>}
  </>;
}
