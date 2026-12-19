// Use the isolated synthetic preview on port 3012.
const {chromium}=require("playwright-core");
const assert=require("node:assert/strict");
const replay=require("../data/warehouse/shadow/summary.json");
// JS bundling can change a ratio by one last-place decimal. Money and counts stay exact.
function compare(actual,expected) {
  if (typeof expected==="number" && !Number.isInteger(expected)) {
    assert(Math.abs(actual-expected)<1e-14);
  } else if (expected && typeof expected==="object") {
    assert.deepEqual(Object.keys(actual).sort(),Object.keys(expected).sort());
    for(const key of Object.keys(expected)) compare(actual[key],expected[key]);
  } else assert.equal(actual,expected);
}
async function verify() {
  const browser=await chromium.launch({executablePath:process.env.I2C_TEST_CHROME});
  const page=await browser.newPage({baseURL:"http://localhost:3012",viewport:{width:1440,height:940}});
  page.setDefaultTimeout(6000);
  const errors=[];
  page.on("pageerror",e=>errors.push(e.message));
  try {
    assert([401,403].includes((await page.request.get("/api/t/acme-in/demo-fx/ar")).status()));
    assert.equal((await page.request.post("/api/session?demo=1")).status(),200);
    for (const [tenant,firm] of Object.entries(replay.firms)) {
      for(const side of ["AR","AP"]){
        const res=await page.request.get("/api/t/"+tenant+"/demo-fx/"+side.toLowerCase());
        assert.equal(res.status(),200);
        const snapshot=await res.json();
        assert(snapshot.shadow, "Missing replay for "+tenant+" "+side);
        compare(snapshot.shadow,firm[side]);
        assert(!snapshot.liquidity);
      }
    }
    for(const path of ["acme-us","acme-in/ap","sharma-ca/practice"]){
      await page.goto("/t/"+path+"?view=agents");
      if(path.includes("practice")) await page.getByRole("tab",{name:"Agents · Shadow"}).click();
      await page.getByRole("table",{name:"Match quality"}).waitFor();
      await page.getByText(/Combined benchmark net flow/).waitFor();
      assert.equal(await page.locator(".agent-report table").first().locator("tbody tr").count(),4);
      assert.equal(await page.getByText(/Ranking AUC/).count(),path.endsWith("/ap")?0:1);
      if(process.env.AGENT_SHOTS && path==="acme-us") await page.screenshot({path:"/tmp/agent-view.png"});
      await page.getByText("Compare weekly results").click();
      assert.equal(await page.locator(".agent-report details table").first().locator("tbody tr").count(),13);
    }
    await page.setViewportSize({width:390,height:844});
    await page.goto("/t/acme-us?view=agents");
    await page.locator(".agent-report").waitFor();
    assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth),390);
    assert.deepEqual(errors,[]);
    console.log("Verified all tenant/module reports, AR, AP, practice, weekly rows, guest denial and mobile.");
  } catch(e){console.error((await page.locator("body").innerText()).slice(0,450));throw e;}
  finally {await browser.close();}
}
verify().catch(e=>{console.error(e);process.exitCode=1});
