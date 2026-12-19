"use client";

import { useEffect, useRef, useState } from "react";
import { createPortal } from "react-dom";
import { useParams } from "next/navigation";

async function request(url, options) {
  const response = await fetch(url, { cache: "no-store", ...options });
  const result = await response.json();
  if (!response.ok) throw new Error(result.message || "Unable to open this file.");
  return result;
}

export default function Original({ kind, id }) {
  const { tenant } = useParams();
  const [open, setOpen] = useState(false);
  const endpoint = "/api/t/" + encodeURIComponent(tenant) + "/" + kind + "/originals?id=" + encodeURIComponent(id);
  return <span onClick={e => e.stopPropagation()} onKeyDown={e => e.stopPropagation()}>
    <button type="button" className="link" title="Preview or download the original file"
      aria-label={"Original file for " + id} onClick={() => setOpen(true)}>Original</button>
    {open && createPortal(<FileDialog key={endpoint} endpoint={endpoint} id={id} close={() => setOpen(false)} />, document.body)}
  </span>;
}

function FileDialog({ endpoint, id, close }) {
  const dialog = useRef(null);
  const [list, setList] = useState(null);
  const [sha, select] = useState("");
  const [preview, setPreview] = useState(null);
  const [error, fail] = useState("");
  const [busy, setBusy] = useState(false);
  const file = list?.files.find(f => f.sha === sha);

  useEffect(() => {
    const el = dialog.current;
    el.showModal();
    const controller = new AbortController();
    request(endpoint, { signal: controller.signal }).then(data => {
      setList(data);
      select(data.files[0]?.sha || "");
    }).catch(e => { if (!controller.signal.aborted) fail(e.message); });
    return () => { controller.abort(); el.close(); };
  }, [endpoint]);

  useEffect(() => {
    if (!sha) return;
    const controller = new AbortController();
    let url;
    setPreview(null);
    fail("");
    request(endpoint + "&sha=" + sha, { signal: controller.signal }).then(({ mime, data }) => {
      if (controller.signal.aborted) return;
      const bytes = Uint8Array.from(atob(data), c => c.charCodeAt(0));
      url = URL.createObjectURL(new Blob([bytes], { type: mime }));
      setPreview({ sha, mime, url, text: mime === "text/plain" ? new TextDecoder().decode(bytes) : null });
    }).catch(e => { if (!controller.signal.aborted) fail(e.message); });
    return () => { controller.abort(); if (url) URL.revokeObjectURL(url); };
  }, [endpoint, sha]);

  async function attach(event) {
    const input = event.target;
    const chosen = input.files[0];
    input.value = "";
    if (!chosen) return;
    if (chosen.size > 5242880) return fail("Choose a file up to 5 MiB.");
    setBusy(true);
    fail("");
    try {
      const body = await new Promise((resolve, reject) => {
        const reader = new FileReader();
        reader.onload = () => resolve(reader.result.split(",")[1]);
        reader.onerror = () => reject(reader.error);
        reader.readAsDataURL(chosen);
      });
      const uploaded = await request(endpoint + "&name=" + encodeURIComponent(chosen.name), { method: "POST", body });
      setList(await request(endpoint));
      select(uploaded.sha);
    } catch (e) { fail(e.message); }
    finally { setBusy(false); }
  }

  return <dialog className="original-dialog" ref={dialog} aria-label={"Original files for " + id}
    onCancel={close} onKeyDown={e => e.stopPropagation()}>
    <div className="drawer-head"><h2>Original files · {id}</h2><button type="button" className="link" onClick={close}>Close</button></div>
    {error && <p role="alert">{error}</p>}
    {!error && (!list || (file && preview?.sha !== sha)) && <p>Loading original…</p>}
    {list && !list.files.length && <p>No original file is linked to this record.</p>}
    {list?.files.length > 1 && <select aria-label="Choose original" value={sha} onChange={e => select(e.target.value)}>
      {list.files.map(f => <option key={f.sha} value={f.sha}>{f.name} · {f.sha.slice(0,8)}</option>)}
    </select>}
    {file && <p>{file.name} · {file.source}</p>}
    {file && preview?.sha === sha && <>
      <a className="button" href={preview.url} download={file.name}>Download original</a>
      {preview.text !== null ? <pre>{preview.text}</pre> : preview.mime === "application/pdf" ?
        <iframe title={file.name} src={preview.url} /> : <img alt={file.name} src={preview.url} />}
    </>}
    {list?.canAttach && <label>Attach original · PDF, PNG or JPEG up to 5 MiB
      <input type="file" disabled={busy} accept=".pdf,.png,.jpg,.jpeg" onChange={attach} />
      <small>Files are retained with this record. Adding a file keeps earlier copies.</small>
    </label>}
  </dialog>;
}
