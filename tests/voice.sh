# Test with synthetic audio only, inside the disposable workspace.
voice="$base/t/one/voice"
owner 400 -d '{"consent":false,"pcm":""}' "$voice/enroll"
owner 400 -d '{"consent":true,"pcm":"AAAA"}' "$voice/enroll"
node -e 'const b=Buffer.alloc(384000);for(let i=0;i<b.length;i+=2)b.writeInt16LE(Math.round(10000*Math.sin(i/30)),i);console.log(JSON.stringify({consent:true,pcm:b.toString("base64")}))' >"$tmp/sample.json"
if [[ -n "${I2C_TEST_VOICE_MODELS:-}" ]]; then
  export I2C_VOICE_MODELS="$I2C_TEST_VOICE_MODELS"
  py="$I2C_VOICE_MODELS/.venv/bin/python"
  "$py" voice/worker.py >"$tmp/worker.log" 2>&1 &
  voicepid=$!
  say -o "$tmp/synthetic.aiff" 'Hello, I hope you are doing well. Could you share an update on the payment when you have a moment? Thank you very much for your time.'
  afconvert -f WAVE -d LEI16@24000 -c 1 "$tmp/synthetic.aiff" "$tmp/test.wav"
  "$py" -c 'import json,sys,base64,wave; print(json.dumps(dict(consent=True,pcm=base64.b64encode(wave.open(sys.argv[1]).readframes(240000)).decode())))' "$tmp/test.wav" >"$tmp/sample.json"
  for i in {1..60}; do grep -q 'worker ready' "$tmp/worker.log" && break; kill -0 "$voicepid" || break; sleep 1; done
  grep -q 'worker ready' "$tmp/worker.log" || { tail "$tmp/worker.log"; exit 1; }
fi
owner 200 --data-binary "@$tmp/sample.json" "$voice/enroll"
owner 200 "$voice"
grep -q '"enrolled":true' "$tmp/body"
owner 200 "$base/t/two/voice"
grep -q '"enrolled":false' "$tmp/body"
if [[ -n "${voicepid:-}" ]]; then
  owner 200 -d '{"language":"English","level":1,"invoice":""}' "$voice/preview"
  node -e 'const a=JSON.parse(require("fs").readFileSync(process.argv[1])),b=Buffer.from(a.wav,"base64");if(!a.script||b.toString("ascii",0,4)!=="RIFF"||b.length<24000||!b.subarray(100).some(x=>x)) process.exit(1)' "$tmp/body"
  echo "Local speech generation passed"
fi
owner 200 -d '{}' "$voice/delete"
owner 200 "$voice"
grep -q '"enrolled":false' "$tmp/body"
# Practice reminders use fee bills. Copying does not count as sending.
sql <<'SQL'
UPDATE tenants SET product='practice' WHERE tenant_id='two';
INSERT INTO practice_clients(client_id,tenant_id,name) VALUES ('pc','two','Test client');
INSERT INTO practice_bills(bill_id,tenant_id,client_id,service,bill_date,due_date,fee_paise,gst_paise,tds_expected_paise)
VALUES ('pb','two','pc','audit',current_date-60,current_date-50,10000,1800,1000);
SQL
follow="$base/t/two/practice/follow-up"
owner 200 "$follow"
node -e 'const [{clientId,tone,text,count}]=JSON.parse(require("fs").readFileSync(process.argv[1]));if(count!==0||tone!=="gentle")process.exit(1);console.log(JSON.stringify({clientId,tone,text}))' "$tmp/body" >"$tmp/fee.json"
owner 200 --data-binary "@$tmp/fee.json" "$follow/copied"
owner 200 --data-binary "@$tmp/fee.json" "$follow/sent"
owner 200 "$follow"
grep -q '"paused":true' "$tmp/body"
grep -q '"count":1' "$tmp/body"
grep -q '"tone":"firm"' "$tmp/body"
sql -c "UPDATE tenants SET product='enterprise' WHERE tenant_id='two'"
echo "Practice reminder test passed"
