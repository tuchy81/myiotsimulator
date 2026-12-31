// Kafka 영역 매뉴얼(docs/manuals/kafka-manual.md)의 화면 캡처. 다시 돌릴 수 있다.
//
//   cd docs/manuals/capture
//   node capture-kafka.js                      # 기본: screens records (읽기 전용)
//   node capture-kafka.js screens records       # 역할별 화면, K7 조회·추적
//   node capture-kafka.js onboard               # 시험 사이트 온보딩(상태 바꿈): 추가 대화상자, 결과, 접속 패키지
//   node capture-kafka.js stop                  # 시험 사이트 중지(상태 바꿈)
//   node capture-kafka.js decom                 # 시험 사이트 폐기(상태 바꿈). 중지 뒤 5분 무유입이어야 한다
//
// 환경변수: KAFKA_CONSOLE (기본 http://localhost:3002), TEST_SITE (기본 HHI-D01-P99), OUT (기본 ../img/kafka)
// 시험 사이트 단계는 TEST_SITE 의 행에서만 버튼을 누른다. 운영 사이트(HHI-D01-P03)를 TEST_SITE 로 주면 거부한다.
// puppeteer-core 는 docs/manuals/tools/node_modules 에서 읽는다 (tools/common.js 의 launch()).
const path = require('path');
const fs = require('fs');
const { launch } = require(path.join(__dirname, '../tools/common.js'));

const BASE = process.env.KAFKA_CONSOLE || 'http://localhost:3002';
const SITE = process.env.TEST_SITE || 'HHI-D01-P99';
const REAL_SITE = 'HHI-D01-P03';
const OUT = path.resolve(__dirname, process.env.OUT || '../img/kafka');
const W = 1440, H = 900;
const sleep = ms => new Promise(r => setTimeout(r, ms));
const phases = process.argv.slice(2).length ? process.argv.slice(2) : ['screens', 'records'];
if (SITE === REAL_SITE) { console.error('TEST_SITE 에 운영 사이트를 줄 수 없다'); process.exit(2); }
fs.mkdirSync(OUT, { recursive: true });
const log = [];

// 안쪽 스크롤 영역(본문, 서랍, 대화상자)이 다 보이도록 창 높이를 늘려서 찍는다 (이전 스크립트와 같은 방식)
async function shot(page, name, opts = {}) {
  const extra = await page.evaluate(() => Math.max(0, ...['.el-main', '.el-drawer__body', '.el-dialog__body', '.el-overlay-dialog', '.el-message-box__message']
    .flatMap(s => [...document.querySelectorAll(s)]).map(e => e.scrollHeight - e.clientHeight)));
  const h = Math.min(H + extra + 20, opts.maxH || 6000);
  if (extra > 0) { await page.setViewport({ width: W, height: h, deviceScaleFactor: 1 }); await sleep(700); }
  if (opts.top !== false) await page.evaluate(() => document.querySelectorAll('.el-main').forEach(e => (e.scrollTop = 0)));
  const file = path.join(OUT, name + '.png');
  await page.screenshot({ path: file, fullPage: true });
  if (extra > 0) { await page.setViewport({ width: W, height: H, deviceScaleFactor: 1 }); await sleep(300); }
  log.push('shot ' + name);
}

async function login(browser, role) {
  const ctx = await browser.createBrowserContext();
  const page = await ctx.newPage();
  await page.setViewport({ width: W, height: H, deviceScaleFactor: 1 });
  page.on('pageerror', e => log.push(`[${role}] pageerror ${String(e).slice(0, 160)}`));
  await page.goto(BASE + '/login', { waitUntil: 'networkidle2' });
  const inputs = await page.$$('input');
  await inputs[0].type(role);
  await inputs[1].type(role);
  await Promise.all([
    page.waitForFunction(() => !location.pathname.startsWith('/login'), { timeout: 15000 }),
    page.keyboard.press('Enter'),
  ]);
  await sleep(1500);
  return { ctx, page };
}

async function go(page, route, wait = 2500) {
  await page.goto(BASE + route, { waitUntil: 'networkidle2', timeout: 30000 }).catch(() => {});
  await sleep(wait);
}

// 보이는 요소 가운데 글자가 정확히 같은 것을 누른다
async function clickText(page, selector, text, { within = null, wait = 2500, contains = false } = {}) {
  const ok = await page.evaluate((selector, text, within, contains) => {
    const root = within ? [...document.querySelectorAll(within.sel)].find(e => e.innerText.includes(within.text)) : document;
    if (!root) return false;
    const el = [...root.querySelectorAll(selector)].find(e => {
      const t = e.innerText.trim();
      return (contains ? t.includes(text) : t === text) && !e.disabled && e.offsetParent !== null;
    });
    if (!el) return false;
    el.click();
    return true;
  }, selector, text, within, contains);
  await sleep(wait);
  if (!ok) log.push(`click miss: ${selector} "${text}"`);
  return ok;
}

// el-select 에서 값을 고른다 (label 로 찾은 form-item 안의 select). 실제 마우스로 열어야 펼쳐진다
async function pickSelect(page, label, optionText) {
  const h = (await page.evaluateHandle((label) => {
    const item = [...document.querySelectorAll('.el-form-item')].find(e => (e.querySelector('.el-form-item__label')?.innerText || '').trim() === label);
    return item ? item.querySelector('.el-select__wrapper') || item.querySelector('.el-select') : null;
  }, label)).asElement();
  if (!h) { log.push('select miss ' + label); return false; }
  await h.click();
  await sleep(500);
  await page.keyboard.type(optionText);
  await sleep(700);
  const opt = (await page.evaluateHandle((t) => [...document.querySelectorAll('.el-select-dropdown__item')]
    .find(e => e.innerText.trim() === t && e.offsetParent !== null) || null, optionText)).asElement();
  if (!opt) { log.push('option miss ' + optionText); return false; }
  await opt.click();
  await sleep(600);
  return true;
}

// 지금 보이는 글자로 el-select 를 찾아 다른 값을 고른다 (label 없는 툴바의 select)
async function pickSelectByShown(page, shownText, optionText) {
  const h = (await page.evaluateHandle((t) => [...document.querySelectorAll('.el-select__wrapper')]
    .find(e => e.innerText.trim() === t) || null, shownText)).asElement();
  if (!h) { log.push('select miss ' + shownText); return false; }
  await h.click();
  await sleep(600);
  const opt = (await page.evaluateHandle((t) => [...document.querySelectorAll('.el-select-dropdown__item')]
    .find(e => e.innerText.trim() === t && e.offsetParent !== null) || null, optionText)).asElement();
  if (!opt) { log.push('option miss ' + optionText); return false; }
  await opt.click();
  await sleep(3500);
  return true;
}

async function setInput(page, label, value) {
  const el = await page.evaluateHandle((label) => {
    const item = [...document.querySelectorAll('.el-form-item')].find(e => (e.querySelector('.el-form-item__label')?.innerText || '').trim() === label);
    return item ? item.querySelector('input') : null;
  }, label);
  const e = el.asElement();
  if (!e) { log.push('input miss ' + label); return false; }
  await e.click({ clickCount: 3 });
  await page.keyboard.press('Backspace');
  await e.type(String(value));
  return true;
}

async function expandFirstRow(page, n = 0) {
  const icons = await page.$$('.el-table__expand-icon');
  if (icons[n]) { await icons[n].click(); await sleep(1200); return true; }
  log.push('no expand icon');
  return false;
}

async function closeOverlays(page) {
  await page.keyboard.press('Escape');
  await sleep(600);
}

// ---------- 화면 (역할별) ----------
async function screens(browser) {
  // 로그인 화면
  {
    const ctx = await browser.createBrowserContext();
    const page = await ctx.newPage();
    await page.setViewport({ width: W, height: H, deviceScaleFactor: 1 });
    await go(page, '/login', 1200);
    await shot(page, 'login');
    await ctx.close();
  }
  // viewer: 메뉴 4개, 권한 없는 화면, K2·K6·K9·K10
  {
    const { ctx, page } = await login(browser, 'viewer');
    await go(page, '/dashboard');
    await shot(page, 'viewer-K2-dashboard');
    await page.goto(BASE + '/records', { waitUntil: 'networkidle2' }).catch(() => {});
    await sleep(700);
    await page.screenshot({ path: path.join(OUT, 'viewer-denied.png') });
    log.push('shot viewer-denied');
    await sleep(3000);
    await go(page, '/groups');
    await shot(page, 'viewer-K6-groups');
    // 그룹 상세: 운영 중인 c09-ingest (멤버 있음 → 재설정 꺼짐)
    await page.evaluate(() => {
      const row = [...document.querySelectorAll('.el-table__body tr')].find(tr => (tr.querySelector('td')?.innerText || '').trim() === 'c09-ingest');
      row && row.click();
    });
    await sleep(3000);
    await shot(page, 'viewer-K6-detail');
    await closeOverlays(page);
    await ctx.close();
  }
  // operator: K4, K7, K8, K10
  {
    const { ctx, page } = await login(browser, 'operator');
    await go(page, '/install', 800);
    await page.screenshot({ path: path.join(OUT, 'operator-denied.png') });
    log.push('shot operator-denied');
    await sleep(3000);
    await go(page, '/sites');
    await shot(page, 'operator-K4-sites');
    // 사이트 상세 (운영 사이트: 보기만)
    await clickText(page, '.el-table__body button', REAL_SITE, { wait: 2500 });
    await shot(page, 'K4-site-detail');
    await closeOverlays(page);
    // 접속 패키지 (운영 사이트: 보기만, 저장하지 않음)
    await clickText(page, '.el-table__body button', '접속 패키지', { within: { sel: '.el-table__body tr', text: REAL_SITE }, wait: 2500 });
    await shot(page, 'K4-package-P03');
    await closeOverlays(page);
    await go(page, '/dlq');
    await pickSelectByShown(page, '최근 1시간', '최근 24시간');
    await shot(page, 'operator-K8-dlq');
    await expandFirstRow(page, 0);
    await shot(page, 'K8-dlq-sample');
    await go(page, '/dlq');
    await clickText(page, '.el-radio-button', '미매핑 (iiot.unmapped.{site})', { wait: 3500 });
    await shot(page, 'operator-K8-unmapped');
    await expandFirstRow(page, 0);
    await shot(page, 'K8-unmapped-sample');
    await go(page, '/alerts');
    await shot(page, 'operator-K10-alerts');
    await clickText(page, '.el-tabs__item', '감사 기록', { wait: 1500 });
    await clickText(page, '.el-main button', '조회', { wait: 3000 });
    await shot(page, 'K10-audit');
    await ctx.close();
  }
  // admin: K1, K2, K3, K5, K6 재설정 미리 보기, K8 운영 조작, K9
  {
    const { ctx, page } = await login(browser, 'admin');
    await go(page, '/install', 4000);
    await shot(page, 'admin-K1-install');
    await go(page, '/dashboard');
    await shot(page, 'admin-K2-dashboard');
    await go(page, '/catalog', 4000);
    await shot(page, 'admin-K3-catalog');
    await go(page, '/acls', 4000);
    await shot(page, 'admin-K5-acls');
    await clickText(page, '.el-collapse-item__header', `User:bridge-${REAL_SITE}`, { contains: true, wait: 1500 });
    await shot(page, 'admin-K5-bridge');
    await go(page, '/groups');
    // 멤버 0명인 그룹(허브 stub 이 hub-services 모드에서 더 쓰지 않는 c09-ingest-stub)에서 미리 보기만 한다. 실행하지 않는다
    await page.evaluate(() => {
      const row = [...document.querySelectorAll('.el-table__body tr')].find(tr => (tr.querySelector('td')?.innerText || '').trim() === 'c09-ingest-stub');
      row && row.click();
    });
    await sleep(3000);
    if (await clickText(page, '.el-drawer button', '오프셋 재설정', { wait: 1200 })) {
      await clickText(page, '.el-dialog button', '영향 미리 보기', { wait: 3000 });
      await shot(page, 'admin-K6-reset-preview');
      await clickText(page, '.el-dialog button', '취소', { wait: 800 });
    }
    await closeOverlays(page);
    await go(page, '/dlq');
    await shot(page, 'admin-K8-ops');
    await go(page, '/schemas');
    await shot(page, 'K9-schemas');
    await go(page, '/sites');
    await shot(page, 'admin-K4-sites');
    await ctx.close();
  }
}

// ---------- K7 레코드 조회·추적 ----------
async function records(browser) {
  const { ctx, page } = await login(browser, 'operator');
  await go(page, '/records', 3000);
  // raw: 살아 있는 엣지의 최근 레코드, jid·tier 열
  await setInput(page, 'key (포함)', 'WELD-EDGE-013');
  await setInput(page, '건수 (최대 500)', '15');
  await clickText(page, '.el-main button', '조회', { wait: 4000 });
  await expandFirstRow(page, 0);
  await shot(page, 'K7-raw-expanded');
  // std: Protobuf StdRecord
  await go(page, '/records', 3000);
  await pickSelect(page, '토픽', `iiot.std.${REAL_SITE}`);
  await setInput(page, '건수 (최대 500)', '10');
  await clickText(page, '.el-main button', '조회', { wait: 4000 });
  await expandFirstRow(page, 0);
  await shot(page, 'K7-std-protobuf');
  // cmd.request: JWS 헤더·클레임
  await go(page, '/records', 3000);
  await pickSelect(page, '토픽', `iiot.cmd.request.${REAL_SITE}`);
  await setInput(page, '건수 (최대 500)', '5');
  await clickText(page, '.el-main button', '조회', { wait: 4000 });
  await expandFirstRow(page, 0);
  await shot(page, 'K7-cmd-request');
  // cmd.result: 엣지가 돌려준 결과
  await go(page, '/records', 3000);
  await pickSelect(page, '토픽', 'iiot.cmd.result');
  await setInput(page, '건수 (최대 500)', '5');
  await clickText(page, '.el-main button', '조회', { wait: 4000 });
  await expandFirstRow(page, 0);
  await shot(page, 'K7-cmd-result');
  // 범위 초과 거부 (501건)
  await go(page, '/records', 3000);
  await setInput(page, '건수 (최대 500)', '501');
  await clickText(page, '.el-main button', '조회', { wait: 2500 });
  await page.screenshot({ path: path.join(OUT, 'K7-limit-exceeded.png') });
  log.push('shot K7-limit-exceeded');
  // 키 흐름 추적: 살아 있는 장치, 꺼진 엣지
  for (const [key, name] of [['WELD-EDGE-013/PLC-03', 'K7-trace-live'], ['WELD-EDGE-012/PLC-03', 'K7-trace-offline']]) {
    await go(page, '/records', 3000);
    const el = (await page.evaluateHandle(() => {
      const h3 = [...document.querySelectorAll('h3')].find(e => e.innerText.includes('키 흐름 추적'));
      const ins = h3 ? [...h3.parentElement.querySelectorAll('form input')] : [];
      return ins[ins.length - 1] || null;
    })).asElement();
    if (el) { await el.click({ clickCount: 3 }); await el.type(key); }
    await clickText(page, '.el-main button', '추적', { wait: 6000 });
    // 추적 구역만 보이게: 위쪽 조회 구역을 접는다
    await page.evaluate(() => {
      const h3 = [...document.querySelectorAll('h3')].find(e => e.innerText.includes('키 흐름 추적'));
      const sec = h3 && h3.parentElement;
      [...document.querySelectorAll('.el-main .section')].forEach(s => { if (s !== sec) s.style.display = 'none'; });
    });
    await shot(page, name);
  }
  await ctx.close();
}

// ---------- 시험 사이트 (상태를 바꾼다) ----------
async function onboard(browser) {
  const { ctx, page } = await login(browser, 'operator');
  await go(page, '/sites');
  const exists = await page.evaluate(s => document.querySelector('.el-main').innerText.includes(s), SITE);
  if (exists) { log.push(`${SITE} 이미 있음 — 추가 단계 건너뜀`); }
  else {
    await clickText(page, '.el-main button', '사이트 추가', { wait: 1000 });
    await setInput(page, '사이트 코드', SITE);
    await sleep(400);
    await shot(page, 'K4-add-dialog');
    await clickText(page, '.el-dialog button', '추가', { wait: 8000 });
    await shot(page, 'K4-add-result');
    await clickText(page, '.el-dialog button', '접속 패키지 내보내기', { wait: 2500 });
    await shot(page, 'K4-package-P99');
    await closeOverlays(page);
  }
  await go(page, '/sites', 6000);
  await shot(page, 'K4-sites-with-test');
  await ctx.close();
}

async function stop(browser) {
  const { ctx, page } = await login(browser, 'operator');
  await go(page, '/sites');
  const ok = await clickText(page, '.el-table__body button', '중지', { within: { sel: '.el-table__body tr', text: SITE }, wait: 1000 });
  const title = await page.evaluate(() => document.querySelector('.el-message-box__title')?.innerText || '');
  if (ok && title.includes(SITE) && !title.includes(REAL_SITE)) {
    await shot(page, 'K4-stop-confirm');
    await clickText(page, '.el-message-box button', '중지', { wait: 3000 });
  } else { log.push(`중지 대화상자 확인 실패 (${title}) — 누르지 않음`); await closeOverlays(page); }
  await ctx.close();
  const a = await login(browser, 'admin');
  await go(a.page, '/sites', 3000);
  await shot(a.page, 'K4-admin-stopped');
  await a.ctx.close();
}

async function decom(browser) {
  const { ctx, page } = await login(browser, 'admin');
  await go(page, '/sites');
  const ok = await clickText(page, '.el-table__body button', '폐기', { within: { sel: '.el-table__body tr', text: SITE }, wait: 1000 });
  const title = await page.evaluate(() => document.querySelector('.el-message-box__title')?.innerText || '');
  if (!ok || !title.includes(SITE)) { log.push(`폐기 대화상자 없음 (${title})`); await ctx.close(); return; }
  await page.type('.el-message-box input', '매뉴얼 시연용 시험 사이트 정리');
  await shot(page, 'K4-decom-reason');
  await clickText(page, '.el-message-box button', '다음', { wait: 1000 });
  await page.type('.el-message-box input', 'ops-lead');
  await clickText(page, '.el-message-box button', '다음', { wait: 6000 });
  const t2 = await page.evaluate(() => document.querySelector('.el-message-box__title')?.innerText || '');
  if (t2.includes('영향 확인') && t2.includes(SITE)) {
    await shot(page, 'K4-decom-impact');
    await clickText(page, '.el-message-box button', '실행', { wait: 10000 });
  } else {
    log.push(`영향 확인 대화상자 없음 (${t2})`);
    await page.screenshot({ path: path.join(OUT, 'K4-decom-refused.png') });
  }
  await go(page, '/sites', 3000);
  await shot(page, 'K4-after-decom');
  await ctx.close();
}

(async () => {
  const browser = await launch();
  try {
    for (const p of phases) {
      const fn = { screens, records, onboard, stop, decom }[p];
      if (!fn) throw new Error('모르는 단계: ' + p);
      log.push('== ' + p);
      await fn(browser);
    }
  } finally {
    await browser.close();
  }
  console.log(log.join('\n'));
})().catch(e => { console.error('CAPTURE FAILED', e); console.log(log.join('\n')); process.exit(1); });
