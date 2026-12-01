// 추가 캡처: 엣지 상세(흐름 추적), 레코드 조회 결과, 키 흐름 추적. 사용: node cap2.js <출력 디렉터리>
const puppeteer = require('puppeteer-core');
const path = require('path'), os = require('os');
const OUT = process.argv[2];
const sleep = ms => new Promise(r => setTimeout(r, ms));
// 안쪽 스크롤 영역(본문, 서랍)이 다 보이도록 창 높이를 늘려서 찍는다
async function shot(page, file) {
  const extra = await page.evaluate(() => Math.max(0, ...['.el-main', '.el-drawer__body', '.el-dialog__body']
    .flatMap(s => [...document.querySelectorAll(s)]).map(e => e.scrollHeight - e.clientHeight)));
  const h = Math.min(900 + extra + 20, 6000);
  if (extra > 0) { await page.setViewport({ width: 1440, height: h, deviceScaleFactor: 1 }); await new Promise(r => setTimeout(r, 700)); }
  await page.screenshot({ path: file, fullPage: true });
  if (extra > 0) { await page.setViewport({ width: 1440, height: 900, deviceScaleFactor: 1 }); await new Promise(r => setTimeout(r, 300)); }
}


async function login(browser, base, role) {
  const ctx = await browser.createBrowserContext();
  const page = await ctx.newPage();
  await page.setViewport({ width: 1440, height: 900, deviceScaleFactor: 1 });
  await page.goto(base + '/login', { waitUntil: 'networkidle2' });
  const inputs = await page.$$('input');
  await inputs[0].type(role);
  await inputs[1].type(role);
  await Promise.all([
    page.waitForFunction(() => !location.pathname.startsWith('/login'), { timeout: 15000 }),
    page.keyboard.press('Enter'),
  ]);
  await sleep(1200);
  return { ctx, page };
}

async function clickText(page, selector, text) {
  const ok = await page.evaluate((selector, text) => {
    const el = [...document.querySelectorAll(selector)].find(e => e.innerText.trim() === text && !e.disabled);
    if (!el) return false;
    el.click();
    return true;
  }, selector, text);
  await sleep(3000);
  return ok;
}

(async () => {
  const browser = await puppeteer.launch({
    executablePath: '/usr/bin/chromium-browser', headless: 'new',
    userDataDir: path.join(os.homedir(), 'snap/chromium/common/cap-profile'),
    args: ['--no-sandbox', '--disable-gpu', '--lang=ko-KR', '--force-color-profile=srgb'],
  });
  const log = [];
  for (const role of ['viewer', 'operator']) {
    const { ctx, page } = await login(browser, 'http://localhost:3001', role);
    await page.goto('http://localhost:3001/edges', { waitUntil: 'networkidle2' });
    await sleep(2000);
    const link = await page.$('.el-table .el-link');
    const ok = !!link;
    if (link) { await link.click(); await sleep(3500); }
    log.push(`site ${role} edge detail click=${ok}`);
    await shot(page, `${OUT}/site-${role}-D3-detail.png`);
    await ctx.close();
  }
  for (const role of ['operator', 'admin']) {
    const { ctx, page } = await login(browser, 'http://localhost:3002', role);
    await page.goto('http://localhost:3002/records', { waitUntil: 'networkidle2' });
    await sleep(2000);
    const ok = await clickText(page, '.el-main button', '조회');
    log.push(`kafka ${role} records query click=${ok}`);
    await shot(page, `${OUT}/kafka-${role}-K7-result.png`);
    if (role === 'operator') {
      const h = await page.evaluateHandle(() => {
        const h3 = [...document.querySelectorAll('h3')].find(e => e.innerText.includes('키 흐름 추적'));
        const form = h3 && (h3.parentElement.querySelector('form'));
        const ins = form ? [...form.querySelectorAll('input')] : [];
        return ins[ins.length - 1] || null;
      });
      const el = h.asElement();
      if (el) { await el.click({ clickCount: 3 }); await el.type('WELD-EDGE-012/PLC-03'); }
      const t = await clickText(page, '.el-main button', '추적');
      await page.evaluate(() => { const h3 = [...document.querySelectorAll('h3')].find(e => e.innerText.includes('키 흐름 추적')); if (h3) h3.scrollIntoView(); });
      log.push(`kafka ${role} trace click=${t}`);
      await shot(page, `${OUT}/kafka-${role}-K7-trace.png`);
    }
    await ctx.close();
  }
  console.log(log.join('\n'));
  await browser.close();
})().catch(e => { console.error('CAPTURE FAILED', e); process.exit(1); });
