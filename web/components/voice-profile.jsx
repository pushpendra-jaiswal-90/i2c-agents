"use client";

import { useEffect, useRef, useState } from "react";
import { I2C } from "@/lib/api";
import { useAction, useLoad, ErrorNote } from "@/components/ui";
import Memo from "@/components/memo";

export const tones=["","Friendly","Gentle","Direct","Assertive","Firm"];
export const languages=["English","Hindi","Hinglish"];

function base64(bytes) {
  let binary="";
  for(let i=0;i<bytes.length;i+=8192) binary+=String.fromCharCode(...bytes.subarray(i,i+8192));
  return btoa(binary);
}

// Send only the selected mono reference, never the original container or its metadata.
async function extract(file) {
  if (file.size>24*1024*1024) throw Error("Choose a recording smaller than 24 MB.");
  const ctx=new AudioContext();
  try {
    const decoded=await ctx.decodeAudioData(await file.arrayBuffer());
    if (decoded.duration<6) throw Error("Please record at least six seconds of clear speech.");
    const frames=Math.min(240000,Math.round(decoded.duration*24000));
    const render=new OfflineAudioContext(1,frames,24000);
    const source=render.createBufferSource();
    source.buffer=decoded;
    source.connect(render.destination);
    source.start();
    const samples=(await render.startRendering()).getChannelData(0);
    const pcm=new Int16Array(frames);
    for(let i=0;i<frames;i++) pcm[i]=Math.round(Math.max(-1,Math.min(1,samples[i]))*32767);
    const bytes=new Uint8Array(pcm.buffer);
    const header=new DataView(new ArrayBuffer(44));
    for(const [offset,text] of [[0,"RIFF"],[8,"WAVEfmt "],[36,"data"]])
      [...text].forEach((c,i)=>header.setUint8(offset+i,c.charCodeAt(0)));
    for(const [offset,value] of [[4,36+bytes.length],[16,16],[24,24000],[28,48000],[40,bytes.length]])
      header.setUint32(offset,value,true);
    for(const [offset,value] of [[20,1],[22,1],[32,2],[34,16]]) header.setUint16(offset,value,true);
    return {pcm:base64(bytes),src:"data:audio/wav;base64,"+base64(new Uint8Array(await new Blob([header.buffer,bytes]).arrayBuffer()))};
  } finally {await ctx.close();}
}

export function VoiceProfile({tenant}) {
  const status=useLoad(()=>I2C.voiceStatus(tenant),[tenant]);
  const [sample,setSample]=useState(null);
  const [consent,setConsent]=useState(false);
  const [error,setError]=useState("");
  const [lang,setLang]=useState("Hinglish");
  const [level,setLevel]=useState(1);
  const [version,setVersion]=useState(0);
  const selection=useRef(0);
  const act=useAction();
  const enrolled=status.data?.enrolled;
  async function choose(file) {
    const n=++selection.current;
    setConsent(false);setSample(null);setError("");
    if (!file) return;
    try {
      const audio=await extract(file);
      if(selection.current===n) setSample(audio);
    } catch(e) {if(selection.current===n) setError(e.message);}
  }
  async function refresh() {
    choose(null);setVersion(v=>v+1);await status.reload();
  }
  return <>
    <h2>My voice</h2>
    <p>Only your signed-in account can generate reminders with this profile for this company.</p>
    <ErrorNote error={status.error || act.error || error}/>
    {status.data && !status.data.configured && <p className="note bad">The local voice worker is not configured. Manual recording is still available.</p>}
    {enrolled && <section className="kpi">
      <strong>Voice enrolled</strong>
      <div className="row">
        <label>Language<select value={lang} onChange={e=>setLang(e.target.value)}>{languages.map(l=><option key={l}>{l}</option>)}</select></label>
        <label>Preview tone<select value={level} onChange={e=>setLevel(Number(e.target.value))}>{tones.slice(1).map((v,i)=><option value={i+1} key={v}>{v}</option>)}</select></label>
      </div>
      {status.data.configured && <Clone key={version+lang+level} tenant={tenant} language={lang} level={level}/>}
      <button className="link" disabled={!!act.busy} onClick={()=>{
        if(window.confirm("Delete this voice profile? This cannot recall audio already shared or downloaded.")) act.run("delete",()=>I2C.deleteVoice(tenant),refresh);
      }}>Delete my voice</button>
    </section>}
    {status.data?.configured && <fieldset disabled={!!act.busy} key={version}>
      <legend>{enrolled?"Replace my voice":"Add my voice"}</legend>
      <Memo onSample={choose}/>
      <label>Or upload your own audio · first 10 seconds only
        <input type="file" accept="audio/*,.m4a" onChange={e=>choose(e.target.files[0])}/>
      </label>
      {sample && <><p>Listen to the exact clip that will be saved.</p><audio controls src={sample.src}/></>}
      <p className="muted">We store the selected clip encrypted in this workspace and send it to the local speech worker to synthesize reminders. You can remove it here.</p>
      <label className="check"><input type="checkbox" checked={consent} disabled={!sample} onChange={e=>setConsent(e.target.checked)}/>This is my own voice. I consent to cloning it for collection reminders.</label>
      <button disabled={!consent || !sample} onClick={()=>act.run("save",()=>I2C.enrollVoice(tenant,consent,sample.pcm),refresh)}>{enrolled?"Replace profile":"Save my voice"}</button>
    </fieldset>}
  </>;
}

export function Clone({tenant,language,level,invoice="",phone,text,shareable=!!invoice}) {
  const act=useAction();
  const [audio,setAudio]=useState(null);
  const [error,setError]=useState("");
  const generate=()=>act.run("preview",()=>I2C.previewVoice(tenant,language,level,invoice),data=>{
    const file=new File([Uint8Array.from(atob(data.wav),c=>c.charCodeAt(0))],"AI-reminder.wav",{type:"audio/wav"});
    setAudio({...data,file});
  });
  return <div>
    <p className="muted">The voice uses a standard {tones[level].toLowerCase()} script. The accompanying text carries invoice details.</p>
    <button disabled={!!act.busy} onClick={generate}>{act.busy?"Generating locally…":"Preview in my voice"}</button>
    <ErrorNote error={act.error || error}/>
    {audio && <>
      <p><strong>AI voice preview</strong> · {audio.script}</p>
      <div className="row"><audio controls src={"data:audio/wav;base64,"+audio.wav}/>
        {shareable && <a download="AI-reminder.wav" href={"data:audio/wav;base64,"+audio.wav}>Download audio</a>}
        {shareable && navigator.canShare?.({files:[audio.file]}) && <button onClick={async()=>{
          try {await navigator.share({files:[audio.file],text:"AI-generated voice reminder. "+text});}
          catch(e) {if(e.name!=="AbortError") setError("Download and attach the recording manually.");}
        }}>Share audio…</button>}
      </div>
      {shareable && <p className="muted">Verify {phone} in WhatsApp and include the reply link and AI disclosure with the audio.</p>}
    </>}
  </div>;
}
