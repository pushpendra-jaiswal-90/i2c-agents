"use client";

import { useState } from "react";
import { useParams } from "next/navigation";
import { Target } from "@/lib/api";
import { ErrorNote, Loading, useLoad } from "@/components/ui";
import { Act, Empty, words } from "@/components/target";

/** People who can sign in to this company, their role and their state. With single sign-on, people and roles come
  * from your identity provider (SCIM) and changes here are overwritten at their next sign-in. */
export default function People() {
  const { tenant } = useParams();
  const p = useLoad(() => Target.people(tenant), [tenant]);
  const roles = Target.roles();
  const [form, setForm] = useState({ id: "", name: "", role: "cash_analyst", password: "" });
  const [pw, setPw] = useState({});
  const problems = form.id || form.name || form.password ? Array.from(Target.userProblems(form.id, form.name, form.role, form.password)) : [];
  const rows = p.data || [];
  return (
    <div className="page">
      <div className="page-head"><div>
        <h1>People</h1>
        <p className="muted">Each role sees and does only its own work. No one can approve what they asked for, or change their own role.</p>
      </div></div>
      <ErrorNote error={p.error} />
      {!p.data ? <Loading /> : rows.length === 0 ? <Empty>No one here yet.</Empty> : (
        <table>
          <thead><tr><th>Sign-in</th><th>Name</th><th>Role</th><th>Last sign-in</th><th>State</th><th>New password</th><th /></tr></thead>
          <tbody>{rows.map((u) => (
            <tr key={u.id}>
              <td>{u.id}</td><td>{u.name}</td>
              <td><select value={u.role} aria-label={`Role for ${u.name}`} onChange={(e) => Target.changePerson(tenant, u.id, e.target.value, undefined, undefined).then(p.reload, (err) => window.alert(err.message))}>
                {roles.map((r) => <option key={r} value={r}>{words(r)}</option>)}</select></td>
              <td>{u.lastLogin || "never"}</td>
              <td>{u.disabled ? <span className="badge bad">disabled</span> : u.lockedUntil ? <span className="badge warn">locked until {u.lockedUntil}</span> : <span className="badge good">active</span>}</td>
              <td><input type="password" autoComplete="new-password" aria-label={`New password for ${u.name}`} value={pw[u.id] || ""} onChange={(e) => setPw({ ...pw, [u.id]: e.target.value })} />
                {pw[u.id] && <Act label="Set" run={() => Target.changePerson(tenant, u.id, undefined, pw[u.id], undefined)} after={() => { setPw({ ...pw, [u.id]: "" }); p.reload(); }} />}</td>
              <td><Act label={u.disabled ? "Enable" : "Disable"} confirm={u.disabled ? undefined : `Disable ${u.name}? Their sessions end now.`}
                run={() => Target.changePerson(tenant, u.id, undefined, undefined, !u.disabled)} after={p.reload} /></td>
            </tr>))}</tbody>
        </table>
      )}
      <section className="panel">
        <h2>Add a person</h2>
        <div className="row">
          <label>Sign-in <input value={form.id} onChange={(e) => setForm({ ...form, id: e.target.value })} placeholder="asha.k" /></label>
          <label>Name <input value={form.name} onChange={(e) => setForm({ ...form, name: e.target.value })} /></label>
          <label>Role <select value={form.role} onChange={(e) => setForm({ ...form, role: e.target.value })}>{roles.map((r) => <option key={r} value={r}>{words(r)}</option>)}</select></label>
          <label>First password <input type="password" autoComplete="new-password" value={form.password} onChange={(e) => setForm({ ...form, password: e.target.value })} /></label>
          <Act label="Add" kind="primary" disabled={!form.id || problems.length > 0}
            run={() => Target.addPerson(tenant, form.id.trim(), form.name.trim(), form.role, form.password)} after={() => { setForm({ id: "", name: "", role: form.role, password: "" }); p.reload(); }} />
        </div>
        {problems.length > 0 && <ul className="note warn">{problems.map((x) => <li key={x}>{x}</li>)}</ul>}
      </section>
    </div>
  );
}
