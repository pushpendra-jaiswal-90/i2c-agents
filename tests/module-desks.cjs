// Read-only browser checks for the local synthetic preview, using the Playwright dependency in tests/modules.cjs.
const { chromium } = require("playwright-core");
const assert = require("node:assert/strict");

async function verify() {
  const browser = await chromium.launch({ executablePath: process.env.I2C_TEST_CHROME });
  try {
    const page = await browser.newPage({ baseURL: "http://localhost:3012" });
    page.setDefaultTimeout(8000);
    const errors = [];
    page.on("pageerror", e => errors.push(e.message));
    const choose = name => page.locator(".desk").getByRole("button", { name, exact: true }).click();
    assert.equal((await page.request.post("/api/session?demo=1")).status(), 200);
    for (const [path, views] of [["acme-us", ["Invoices", "Receipts", "Follow-ups"]], ["acme-in/ap", ["Bills", "Payments"]]]) {
      await page.goto("/t/" + path);
      await page.locator(".priority-list").waitFor();
      for (const view of views) {
        await choose(view);
        await page.locator(".desk-search").waitFor();
        if (view === "Payments") continue; // Unreleased demo companies can have no payment runs.
        const row = page.locator(".desk tbody tr").first();
        const id = await row.getByRole("link").innerText();
        await page.getByRole("searchbox").fill(id);
        await row.getByRole("button").click();
        const dialog = page.getByRole("dialog");
        await dialog.getByText(/No original file|Download original/).first().waitFor();
        await dialog.getByRole("button", { name: "Close" }).click();
        if (view === "Invoices") {
          const url = "/api/t/acme-in/invoices/originals?id=" + encodeURIComponent(id);
          assert.equal((await page.request.get(url)).status(), 404);
        }
      }
    }
    await page.goto("/t/acme-us/controls");
    for (const [tab, heading] of [["Matching rules","Thresholds"],["Shadow runs","Evaluation gate"],["Models","Models"],["Automation","Autonomy and kill switches"]]) {
      await choose(tab);
      await page.getByRole("heading", {name:heading,exact:true}).waitFor();
    }
    await page.setViewportSize({width:390,height:844});
    await page.goto("/t/acme-in");
    await page.locator(".priority-list tbody tr").first().waitFor();
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth),390);
    assert.deepEqual(errors, []);
    console.log("Module dashboards, file access, controls and phone layout passed");
  } finally {
    await browser.close();
  }
}
verify().catch(e => {console.error(e); process.exitCode = 1;});
