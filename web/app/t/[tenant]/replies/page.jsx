"use client";

import { useState } from "react";
import { useParams } from "next/navigation";
import { Target } from "@/lib/api";
import { ErrorNote, Kpi, Loading, useLoad } from "@/components/ui";
import { Act, Can, Empty, Status, money, pct, words } from "@/components/target";

const intents = ["promise", "paid", "dispute", "question", "out_of_office", "other"];

/** Customer replies to reminders, read for intent (promise to pay, already paid, dispute). A clear reply from a saved
  * contact updates the reminder on its own; anything unclear, from an unknown sender or with instructions in it waits here. */
export default function Replies() {
  const { tenant } = useParams();
  const [status, setStatus] = useState("needs_review");
  const r = useLoad(() => Target.replies(tenant, status || undefined), [tenant, status]);
  const m = useLoad(() => Target.messages(tenant), [tenant]);
  const [paste, setPaste] = useState({ sender: "", subject: "", body: "" });
  const [fix, setFix] = useState({});
  const [msg, setMsg] = useState({ channel: "email", customerId: "", recipient: "", text: "" });
  const rows = r.data || [];
  const sent = m.data || [];
  return (
    <div className="page">
      <div className="page-head"><div>
        <h1>Replies and messages</h1>
        <p className="muted">Emails from customers read for what they mean. Each value shown comes from the email itself.
          Customers under a legal hold get no messages.</p>
      </div></div>
      <ErrorNote error={r.error || m.error} />
      <div className="kpis">
        <Kpi label="Waiting for you">{status === "needs_review" ? rows.length : "-"}</Kpi>
        <Kpi label="Messages sent">{sent.filter((x) => x.status === "sent").length}</Kpi>
        <Kpi label="Held back">{sent.filter((x) => x.status !== "sent").length}</Kpi>
      </div>
      <div className="chips">{["needs_review", "applied", "ignored", ""].map((s) => (
        <button key={s} className={status === s ? "chip active" : "chip"} onClick={() => setStatus(s)}>{s ? words(s) : "all"}</button>))}</div>
      {!r.data ? <Loading /> : rows.length === 0 ? <Empty>No replies here.</Empty> : rows.map((x) => (
        <div key={x.replyId} className="card">
          <div className="row spread">
            <span><strong>{x.subject || "(no subject)"}</strong> <span className="muted">from {x.sender}, {x.receivedAt}</span></span>
            <span><Status value={x.status} /></span>
          </div>
          <p>
            <span className="badge neutral">{words(x.intent)}</span>{" "}
            {x.customerId ? <>Customer {x.customerId}</> : <span className="badge warn">sender not a saved contact</span>}
            {x.invoices && x.invoices.length > 0 && <> · invoices {x.invoices.join(", ")}</>}
            {x.promisedDate && <> · promised {x.promisedDate}</>}
            {x.amountCents ? <> · {money(x.amountCents)}</> : null}
            {x.paymentRef && <> · ref {x.paymentRef}</>}
            {x.reason && <> · {x.reason}</>}
            <span className="muted"> · read by {x.readBy}, confidence {pct(x.confidence, 0)}</span>
          </p>
          {x.flags && x.flags.length > 0 && <div className="row">{x.flags.map((f) => <span key={f} className="badge bad">{f}</span>)}</div>}
          {x.decidedBy && <p className="muted">Decided by {x.decidedBy}</p>}
          {x.status === "needs_review" && (
            <Can perm="collections.work">
              <div className="row">
                <label>Intent <select value={(fix[x.replyId] || {}).intent || x.intent} onChange={(e) => setFix({ ...fix, [x.replyId]: { ...fix[x.replyId], intent: e.target.value } })}>
                  {intents.map((i) => <option key={i} value={i}>{words(i)}</option>)}</select></label>
                <label>Promised date <input type="date" value={(fix[x.replyId] || {}).promised || x.promisedDate || ""}
                  onChange={(e) => setFix({ ...fix, [x.replyId]: { ...fix[x.replyId], promised: e.target.value } })} /></label>
                <Act label="Apply" kind="primary" disabled={!x.customerId}
                  run={() => Target.decideReply(tenant, x.replyId, "apply", (fix[x.replyId] || {}).intent, (fix[x.replyId] || {}).promised)} after={r.reload} />
                <Act label="Dismiss" run={() => Target.decideReply(tenant, x.replyId, "dismiss", undefined, undefined)} after={r.reload} />
              </div>
            </Can>
          )}
        </div>
      ))}
      <Can perm="collections.work">
        <section className="panel">
          <h2>Read a reply</h2>
          <p className="muted">Paste an email a customer sent. Mailbox connections deliver these on their own.</p>
          <div className="row">
            <label>From <input type="email" value={paste.sender} onChange={(e) => setPaste({ ...paste, sender: e.target.value })} /></label>
            <label>Subject <input value={paste.subject} onChange={(e) => setPaste({ ...paste, subject: e.target.value })} /></label>
          </div>
          <textarea rows={6} value={paste.body} aria-label="Email text" onChange={(e) => setPaste({ ...paste, body: e.target.value })} />
          <Act label="Read" kind="primary" disabled={!paste.sender || !paste.body.trim()}
            run={() => Target.readReply(tenant, paste.sender.trim(), paste.subject, paste.body)} after={() => { setPaste({ sender: "", subject: "", body: "" }); r.reload(); }} />
        </section>
        <section className="panel">
          <h2>Send a message</h2>
          <div className="row">
            <label>Channel <select value={msg.channel} onChange={(e) => setMsg({ ...msg, channel: e.target.value })}>
              <option value="email">Email</option><option value="whatsapp">WhatsApp</option></select></label>
            <label>Customer id <input value={msg.customerId} onChange={(e) => setMsg({ ...msg, customerId: e.target.value })} /></label>
            <label>To <input value={msg.recipient} placeholder={msg.channel === "email" ? "name@company.com" : "+91…"} onChange={(e) => setMsg({ ...msg, recipient: e.target.value })} /></label>
          </div>
          <textarea rows={4} value={msg.text} aria-label="Message" maxLength={4000} onChange={(e) => setMsg({ ...msg, text: e.target.value })} />
          <Act label="Send" kind="primary" disabled={!msg.recipient || !msg.text.trim()}
            run={() => Target.sendMessage(tenant, msg.channel, msg.customerId.trim() || undefined, msg.recipient.trim(), msg.text)} after={() => { setMsg({ ...msg, text: "" }); m.reload(); }} />
        </section>
      </Can>
      <section className="panel">
        <h2>Sent messages</h2>
        {!m.data ? <Loading /> : sent.length === 0 ? <Empty>No messages yet.</Empty> : (
          <table>
            <thead><tr><th>When</th><th>Channel</th><th>Customer</th><th>To</th><th>Mode</th><th>Status</th><th>Detail</th></tr></thead>
            <tbody>{sent.map((x) => (
              <tr key={x.messageId}><td>{x.at}</td><td>{x.channel}</td><td>{x.customerId || "-"}</td><td>{x.recipient}</td><td>{x.mode}</td><td><Status value={x.status} /></td><td className="muted">{x.detail}</td></tr>))}</tbody>
          </table>
        )}
      </section>
    </div>
  );
}
