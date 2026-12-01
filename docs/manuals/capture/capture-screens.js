// 두 콘솔의 화면을 역할별로 캡처한다. 사용: node cap.js <출력 디렉터리>
const puppeteer = require('puppeteer-core');
const fs = require('fs'), path = require('path'), os = require('os');
const OUT = process.argv[2];
const consoles = {
  site: { base: 'http://localhost:3001', routes: [['D1', 'install'], ['D2', 'dashboard'], ['D3', 'edges'], ['D4', 'onboarding'], ['D5', 'broker'], ['D6', 'bridge'], ['D7', 'certs'], ['D8', 'deploy'], ['D9', 'ext'], ['D10', 'alerts']] },
  kafka: { base: 'http://localhost:3002', routes: [['K1', 'install'], ['K2', 'dashboard'], ['K3', 'catalog'], ['K4', 'sites'], ['K5', 'acls'], ['K6', 'groups'], ['K7', 'records'], ['K8', 'dlq'], ['K9', 'schemas'], ['K10', 'alerts']] },
};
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

const collectButtons = sel => [...document.querySelectorAll(sel)]
  .map(b => ({ t: b.innerText.trim().split('\n').join(' '), d: b.disabled || b.classList.contains('is-disabled') }))
  .filter(b => b.t);

(async () => {
  const browser = await puppeteer.launch({
    executablePath: '/usr/bin/chromium-browser', headless: 'new',
    userDataDir: path.join(os.homedir(), 'snap/chromium/common/cap-profile'),
    args: ['--no-sandbox', '--disable-gpu', '--lang=ko-KR', '--force-color-profile=srgb'],
  });
  const report = [];
  for (const [cname, c] of Object.entries(consoles)) {
    for (const role of ['viewer', 'operator', 'admin']) {
      const ctx = await browser.createBrowserContext();
      const page = await ctx.newPage();
      await page.setViewport({ width: 1440, height: 900, deviceScaleFactor: 1 });
      const errors = [];
      page.on('pageerror', e => errors.push(String(e).slice(0, 150)));
      await page.goto(c.base + '/login', { waitUntil: 'networkidle2' });
      if (role === 'viewer') await page.screenshot({ path: `${OUT}/${cname}-login.png` });
      const inputs = await page.$$('input');
      await inputs[0].type(role);
      await inputs[1].type(role);
      await Promise.all([
        page.waitForFunction(() => !location.pathname.startsWith('/login'), { timeout: 15000 }),
        page.keyboard.press('Enter'),
      ]);
      await sleep(1500);
      let deniedShot = false;
      for (const [code, route] of c.routes) {
        await page.goto(`${c.base}/${route}`, { waitUntil: 'networkidle2', timeout: 30000 }).catch(() => {});
        await sleep(2500);
        const landed = new URL(page.url()).pathname.slice(1);
        const allowed = landed === route;
        const menu = await page.evaluate(() => [...document.querySelectorAll('.el-menu-item')].map(e => e.innerText.trim().split('\n').join(' ')).filter(Boolean));
        const buttons = await page.evaluate(collectButtons, '.el-main button');
        if (allowed) {
          await shot(page, `${OUT}/${cname}-${role}-${code}.png`);
        } else if (!deniedShot) {
          deniedShot = true;
          await page.screenshot({ path: `${OUT}/${cname}-${role}-${code}-denied.png` });
        }
        report.push({ console: cname, role, code, route, allowed, landed, menu, buttons, errors: errors.splice(0) });
        // 상세: 첫 행을 눌러 본다 (엣지 상세, 사이트 상세, 그룹 상세)
        if (allowed && ['D3', 'K4', 'K6'].includes(code)) {
          const row = await page.$('.el-table__body tr');
          if (row) {
            await row.click().catch(() => {});
            await sleep(2500);
            await shot(page, `${OUT}/${cname}-${role}-${code}-detail.png`);
            const b2 = await page.evaluate(collectButtons, '.el-drawer button, .el-dialog button, .el-main button');
            report.push({ console: cname, role, code: code + '-detail', buttons: b2 });
            await page.keyboard.press('Escape');
          }
        }
      }
      await ctx.close();
    }
  }
  fs.writeFileSync(`${OUT}/report.json`, JSON.stringify(report, null, 1));
  await browser.close();
})().catch(e => { console.error('CAPTURE FAILED', e); process.exit(1); });
