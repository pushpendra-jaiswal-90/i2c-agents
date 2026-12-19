// Local synthetic preview only. Compare the web snapshot with the warehouse export.
const {chromium}=require("playwright-core");
const {pathToFileURL}=require("node:url");
const assert=require("node:assert/strict");
const data=require("../data/warehouse/mixed/results.json");
async function verify(){
  const browser=await chromium.launch({executablePath:process.env.I2C_TEST_CHROME});
  const p=await browser.newPage({baseURL:"http://localhost:3012",viewport:{width:1440,height:960}});
  p.setDefaultTimeout(5000);
  const errors=[];
  p.on("pageerror",e=>errors.push(e.message));
  try{
    const unauthorized=await p.request.get("/api/t/acme-us/demo-fx/ar");
    assert([401,403].includes(unauthorized.status()),"Access without login");
    assert.equal((await p.request.post("/api/session?demo=1")).status(),200);
    await p.goto(pathToFileURL(process.cwd()+"/data/warehouse/mixed/dashboard.html").href);
    for(const [i,firm] of data.firms.entries()){
      await p.selectOption("#company",String(i));
      for(const side of ["AR","AP"]){
        await p.click("#"+side);
        assert.equal(await p.locator("#exposure tr").count(),5);
        assert.equal(await p.locator("#partial tr").count(),5);
        const res=await p.request.get("/api/t/"+firm.tenant+"/demo-fx/"+side.toLowerCase());
        assert.equal(res.status(),200,firm.tenant+" "+side);
        const json=await res.json();
        assert.deepEqual(json.portfolio,firm.portfolio.filter(r=>r.side===side));
        for(const unit of data.currencies){
          await p.selectOption("#report",unit);
          const rows=json.portfolio.filter(r=>r.reporting===unit);
          assert.equal(rows.length,5);
          assert(rows.every(r=>r.partial_count>0));
          const total=rows.reduce((n,r)=>n+r.open_reporting,0);
          const value=await p.locator("#total td").nth(4).innerText();
          assert.equal(Number(value.replace(/\D/g,"")),total);
        }
      }
    }
    await p.selectOption("#original","GBP");
    assert.equal(await p.locator("#exposure tr").count(),1);
    console.log("50 offline reporting totals and 10 module snapshots passed");
    for(const [path,side] of [["acme-us","AR"],["acme-in/ap","AP"],["sharma-ca/practice","AR"]]){
      await p.goto("/t/"+path+"?view=fx");
      if(path.includes("practice")) await p.getByRole("tab",{name:/Mixed currencies/}).click();
      const table=p.getByRole("table",{name:"Currency exposure"});
      await table.waitFor();
      assert.equal(await table.locator("tbody tr").count(),5);
      if(process.env.FX_SHOTS)await p.screenshot({path:"/tmp/i2c-fx-"+side+".png"});
      await p.selectOption('[aria-label="Reporting currency"]',"EUR");
      await p.selectOption('[aria-label="Original currency"]',"INR");
      const row=data.firms.find(f=>f.tenant===path.split("/")[0]).portfolio.find(r=>r.side===side&&r.currency==="INR"&&r.reporting==="EUR");
      const td=await table.locator("tbody td").nth(4).innerText();
      assert.equal(Number(td.replace(/\D/g,"")),row.open_reporting);
      assert.equal(await table.locator("tbody tr").count(),1);
    }
    await p.goto("/t/acme-us");
    await p.getByRole("button",{name:"Invoices",exact:true}).click();
    await p.locator(".fx-estimate select").selectOption("INR");
    await p.locator(".desk tbody tr").first().waitFor();
    assert((await p.locator(".desk tbody tr").first().innerText()).includes("INR"));
    await p.setViewportSize({width:390,height:844});
    await p.goto("/t/acme-in/ap?view=fx");
    await p.locator(".fx-board table").first().waitFor();
    assert.equal(await p.evaluate(()=>document.documentElement.scrollWidth),390);
    assert.deepEqual(errors,[]);
    console.log("AR, AP, practice, ledger and mobile checks passed");
  }catch(e){
    console.error(errors, (await p.locator("body").innerText()).slice(0,350));throw e;
  }finally{await browser.close()}
}
verify().catch(e=>{console.error(e);process.exitCode=1});
