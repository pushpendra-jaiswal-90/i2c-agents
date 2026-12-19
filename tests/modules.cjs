// Optional browser pass for tests/workspace.sh using its isolated individual account.
const {chromium}=require("playwright-core");
const assert=require("node:assert/strict");

async function checkModules() {
  const browser=await chromium.launch({executablePath:process.env.I2C_TEST_CHROME});
  const page=await browser.newPage({baseURL:"http://127.0.0.1:18910"});
  page.setDefaultTimeout(8000);
  const errors=[];
  page.on("pageerror",e=>errors.push(e.message));
  const button=name=>page.getByRole("button",{name,exact:true});
  const link=name=>page.getByRole("link",{name,exact:true});
  const heading=name=>page.getByRole("heading",{name,exact:true}).waitFor();
  try {
    const auth=await page.request.post("/api/session",{headers:{Authorization:"Bearer "+process.env.I2C_KEY}});
    assert.equal(auth.status(),200);
    if(process.env.I2C_EXPECT) {
      const state=process.env.I2C_EXPECT;
      await page.goto("/");
      await heading("Companies");
      if(state==="none") await heading("Choose a paid module to start");
      else await link(state==="ap"?"Payables (AP)":"Receivables (AR)").first().waitFor();
      for(const [id,name] of [["ap","Payables (AP)"],["ar","Receivables (AR)"]])
        assert.equal(await link(name).count(),state===id?2:0);
      await page.goto(state==="ar"?"/t/one/ap":"/t/one/collections");
      await heading("Module unavailable");
      console.log("Browser subscription state passed",state);
      return;
    }
    await page.goto("/t/one");
    await heading("Accounts receivable");
    await link("AR marketplace").click();
    await button("AR purchase").waitFor();
    assert.equal(await button("Refinancing").count(),0);
    await link("Payables (AP)").click();
    await heading("Accounts payable");
    assert.equal(await link("Collections").count(),0);
    await link("AP financing").click();
    await button("Refinancing").click();
    await heading("Eligible bills");
    assert.equal(await button("AR purchase").count(),0);
    await link("Needs attention").click();
    await heading("AP · Needs attention");
    await link("Receivables (AR)").click();
    await link("Collections").click();
    await button("My voice").click();
    await page.getByText("Add my voice",{exact:true}).waitFor();
    await page.reload();
    await button("Review & contact").first().click();
    await button("Contact AP").click();
    const channel=page.getByLabel("Channel",{exact:false});
    await channel.selectOption("email");
    await page.getByLabel("Language").selectOption("Hindi");
    assert.match(await page.locator("textarea").inputValue(),/नमस्ते/);
    await channel.selectOption("voice");
    await page.getByRole("button",{name:/Prepare private/}).click();
    await link("Open WhatsApp").waitFor();
    await button("Cancel and disable link").click();
    await page.getByText("Reply link closed",{exact:true}).first().waitFor();
    assert.deepEqual(errors,[]);
    console.log("AR, AP and reminder browser checks passed");
  } catch(err) {
    console.error((await page.locator("body").innerText()).slice(-650));
    throw err;
  } finally {await browser.close();}
}
checkModules().catch(e=>{console.error(e);process.exitCode=1;});
