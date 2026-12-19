"""Local, single-request MLX worker. No user identifiers or transcripts in requests."""
import base64
import hmac
import io
import json
import os
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from unittest.mock import patch

os.environ["HF_HUB_OFFLINE"] = "1"
os.environ["HF_HUB_DISABLE_TELEMETRY"] = "1"

import mlx.core as mx
import numpy as np
from mlx_audio.tts.models.chatterbox.chatterbox import Model
from scipy.io.wavfile import write
from scipy.signal import butter, resample_poly, sosfiltfilt

SCRIPTS = {
    "English": [
        "Hi, hope you're doing well. Whenever you have a moment, could you share a quick payment update? Thanks so much.",
        "Hi, just a gentle reminder about the invoice. Could you let me know when the payment is planned? Thank you.",
        "Hello, I'm following up on the outstanding balance. Could you confirm the expected payment date, please?",
        "Hello, the payment is overdue. Please confirm a payment date today, or let us know if there's an issue.",
        "Hello, the balance remains overdue. Please send a written update today confirming the payment date and any outstanding issues.",
    ],
    "Hindi": [
        "नमस्ते जी, आशा है आप अच्छे होंगे। जब आपको सुविधा हो, तो भुगतान के बारे में बता दीजिएगा। बहुत धन्यवाद।",
        "नमस्ते जी, बिल की बस एक छोटी सी याद दिलानी थी। भुगतान कब तक हो पाएगा, बता दीजिएगा। धन्यवाद।",
        "नमस्ते, बकाया राशि के बारे में पूछना था। कृपया भुगतान की तारीख बता दीजिए।",
        "नमस्ते, भुगतान की तारीख निकल गई है। कृपया आज ही नई तारीख बताइए। कोई दिक्कत है तो हमें बताइए।",
        "नमस्ते, राशि अभी भी बकाया है। कृपया आज लिखित में भुगतान की तारीख और किसी भी समस्या की जानकारी दीजिए।",
    ],
    "Hinglish": [
        "हेलो जी, कैसे हैं आप? बस पेमेंट के बारे में पूछना था। जब आपको टाइम मिले, एक छोटा सा अपडेट दे दीजिएगा। थैंक यू।",
        "नमस्ते जी, इनवॉइस का एक छोटा सा रिमाइंडर था। पेमेंट कब तक हो जाएगी, बता दीजिएगा। थैंक यू।",
        "हेलो जी, पेमेंट अभी पेंडिंग है। प्लीज़ एक बार डेट कन्फर्म कर देंगे?",
        "नमस्ते जी, पेमेंट ओवरड्यू है। प्लीज़ आज एक डेट कन्फर्म कर दीजिए। कोई इश्यू है तो बताइए।",
        "नमस्ते, पेमेंट अभी भी ओवरड्यू है। प्लीज़ आज ही पेमेंट की डेट और किसी भी इश्यू का अपडेट लिखकर भेज दीजिए।",
    ],
}


def load(root):
    # MLX Audio loads its secondary tokenizer via snapshot_download even for local
    # weights. Limit this lookup to the preinstalled directory during model loading.
    def tokenizer(repo_id, **kwargs):
        if repo_id != "mlx-community/S3TokenizerV2":
            raise ValueError("Missing local model")
        return str(root / "tokenizer")

    if not (root / "model/model.safetensors").is_file():
        raise FileNotFoundError("Install Chatterbox weights before starting the voice worker")
    with patch("huggingface_hub.snapshot_download", tokenizer):
        return Model.from_pretrained(root / "model")


def render(model, sample, lang, level):
    ref = np.frombuffer(sample, dtype="<i2").astype(np.float32)
    ref = sosfiltfilt(butter(3, 85, fs=24000, btype="highpass", output="sos"), ref)
    ref = ref * .84 / max(np.max(abs(ref)), 1)
    text = SCRIPTS[lang][level - 1]
    mx.random.seed(53)
    result = next(model.generate(
        text, ref_audio=mx.array(ref, dtype=mx.float32),
        lang_code="en" if lang == "English" else "hi",
        exaggeration=.17 + .035 * (level - 1), cfg_weight=.32,
        temperature=.69, max_new_tokens=430, verbose=False,
    ))
    y = np.asarray(result.audio).squeeze()
    rate = result.sample_rate
    y = y - .31 * sosfiltfilt(butter(2, 2900, fs=rate, btype="high", output="sos"), y)
    if not np.isfinite(y).all() or np.max(abs(y)) < .001:
        raise ValueError("No usable speech")
    y = resample_poly(y, 103, 100)
    y *= min(20000 / np.max(abs(y)), 2400 / np.sqrt(np.mean(y*y)))
    buf = io.BytesIO()
    write(buf, rate, np.pad(y.astype(np.int16), (3000, 5400)))
    return {"script": text, "wav": base64.b64encode(buf.getvalue()).decode("ascii")}


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        self.connection.settimeout(15)
        if self.path != "/preview" or not hmac.compare_digest(
            self.headers.get("Authorization", "").encode(), self.server.auth
        ):
            return self.send_error(403)
        try:
            size = int(self.headers["Content-Length"])
            if not 0 < size <= 641000:
                return self.send_error(413)
            p = json.loads(self.rfile.read(size))
            pcm = base64.b64decode(p["pcm"], validate=True)
            if not 288000 <= len(pcm) <= 480000 or len(pcm) % 2:
                return self.send_error(400)
            lang, level = p["language"], p["level"]
            if lang not in SCRIPTS or type(level) != int or level not in range(1, 6):
                return self.send_error(400)
        except (KeyError, ValueError, TypeError):
            return self.send_error(400)
        try:
            data = json.dumps(render(self.server.model, pcm, lang, level)).encode()
        except Exception:
            return self.send_error(500)
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


if __name__ == "__main__":
    token = os.environ.get("I2C_VOICE_TOKEN", "")
    if len(token) < 32:
        raise SystemExit("Set I2C_VOICE_TOKEN to a dedicated random secret")
    with HTTPServer(("127.0.0.1", 18918), Handler) as server:
        server.auth = ("Bearer " + token).encode()
        server.model = load(Path(os.environ.get("I2C_VOICE_MODELS", "data/voice-models")))
        print("Voice preview worker ready on loopback port 18918", flush=True)
        server.serve_forever()
