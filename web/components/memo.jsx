"use client";

import { useEffect, useRef, useState } from "react";

export default function Memo({ text, phone, onSample }) {
  const active = useRef(null);
  const [recording,setRecording] = useState(false);
  const [file,setFile] = useState(null);
  const [url,setUrl] = useState("");
  const [error,setError] = useState("");
  const [pending,setPending] = useState(false);
  const mounted = useRef(false);
  useEffect(()=>{
    mounted.current=true;
    return ()=>{
      mounted.current=false;
      if(active.current) {
        clearTimeout(active.current.timer);
        active.current.stream.getTracks().forEach(t=>t.stop());
      }
    };
  },[]);
  useEffect(()=>{
    if (!file) return;
    const src=URL.createObjectURL(file);
    setUrl(src);
    return ()=>URL.revokeObjectURL(src);
  },[file]);
  function stop() {
    const recorder=active.current;
    if (recorder?.state==="recording") recorder.stop();
  }
  async function start() {
    let stream;
    setPending(true);setError("");setFile(null);onSample?.(null);
    try {
      if (!navigator.mediaDevices?.getUserMedia || !window.MediaRecorder) throw Error();
      stream=await navigator.mediaDevices.getUserMedia({audio:true});
      if(!mounted.current) {stream.getTracks().forEach(t=>t.stop());return;}
      const type=["audio/mp4","audio/ogg;codecs=opus","audio/webm;codecs=opus"].find(t=>MediaRecorder.isTypeSupported(t));
      const recorder=new MediaRecorder(stream,type?{mimeType:type}:undefined);
      const chunks=[];
      recorder.ondataavailable=e=>{if(e.data.size) chunks.push(e.data);};
      recorder.onstop=()=>{
        clearTimeout(recorder.timer);
        stream.getTracks().forEach(t=>t.stop());
        active.current=null;
        if(!mounted.current) return;
        setRecording(false);
        const mime=recorder.mimeType.split(";")[0];
        const extension=mime==="audio/mp4"?"m4a":mime==="audio/ogg"?"ogg":"webm";
        if(chunks.length) {
          const audio=new File(chunks,"invoice-reminder."+extension,{type:mime});
          setFile(audio);
          onSample?.(audio);
        }
        else setError("No audio captured. Please record again.");
      };
      recorder.start();
      active.current=recorder;
      recorder.timer=setTimeout(stop,onSample ? 10000 : 60000);
      setRecording(true);
    } catch {
      stream?.getTracks().forEach(t=>t.stop());
      setError("Microphone unavailable. Allow microphone access on HTTPS or record directly in WhatsApp.");
    } finally {setPending(false);}
  }
  const share=async()=>{
    try {await navigator.share({files:[file],text});}
    catch(e) {if(e.name!=="AbortError") setError("Download the audio and attach it in WhatsApp.");}
  };
  return <div>
    {onSample ? <p>Speak naturally for 6–10 seconds. Recording stops after 10 seconds.</p> : <p>Record up to 60 seconds in your own voice. The recording stays on this device until you share it.</p>}
    <div className="row">
      <button disabled={pending} onClick={recording?stop:start}>{recording?"Stop recording":file?"Record again":"Record voice memo"}</button>
      {!onSample && file && url && <><audio controls src={url}/><a href={url} download={file.name}>Download audio</a>
        {navigator.canShare?.({files:[file]}) && <button onClick={share}>Share audio…</button>}</>}
    </div>
    {!onSample && <p className="muted small">Choose WhatsApp and verify {phone} in the share sheet, or attach the downloaded file manually. Send the reply link separately if the caption is missing.</p>}
    {error && <p role="alert">{error}</p>}
  </div>;
}
