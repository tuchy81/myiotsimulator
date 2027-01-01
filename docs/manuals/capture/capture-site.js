// 사이트 브로커(DMZ 사이트 스택) 운영 매뉴얼의 스크린샷을 다시 만든다. 다시 돌려도 된다.
//   node docs/manuals/capture/capture-site.js [screens|flow|cli|emqx|all]   (기본 all)
//   ONLY=D4-viewer,D4-operator,D4-admin node … screens   → 화면 가운데 그 이름만 다시 찍는다 (나머지는 건드리지 않는다)
// 출력: docs/manuals/img/site/*.png
//
// 지키는 것 (운영 중인 엣지를 건드리지 않는다)
//  - WELD-EDGE-012/013은 보기만 한다. 예외: WELD-EDGE-013의 메시지 흐름 추적을 잠깐 켰다가 끈다(30분 뒤 자동 중지되는 조회 기능).
//  - 바뀌는 조작(등록·설정 검증·변환·꾸러미·EST 등록·폐기·재발급·삭제)은 일회용 엣지 DOC-EDGE-901(화면), DOC-EDGE-902(명령)로만 한다.
//    끝나면 삭제하고, 삭제가 남기는 EMQX banned 2건, 콘솔 DB의 edge_ban·cert·cert_event 행을 지운다(감사 기록은 남긴다).
//  - 브로커 설정·한도, 마법사, 브리지 전환은 누르지 않는다. 꾸러미의 토큰은 화면에서 가린 뒤 찍는다.
//  - 등록 코드는 가리지 않는다 (화면 모양을 보여야 한다). 일회용 엣지의 코드이고, 그 엣지는 끝에 삭제되어 코드도 같이 지워진다.
// 필요: docs/manuals/tools/node_modules(puppeteer-core), 시스템 Chromium(snap: 저장소 밖 파일을 못 읽으므로 출력은 저장소 안), openssl, curl, docker
const path = require('path'), fs = require('fs'), os = require('os');
const { execFileSync, spawnSync } = require('child_process');
const TOOLS = path.resolve(__dirname, '../tools');
const { launch } = require(path.join(TOOLS, 'common'));

const REPO = path.resolve(__dirname, '../../..');
const OUT = path.resolve(__dirname, '../img/site');
const BASE = process.env.SITE_CONSOLE || 'http://localhost:3001';
const EMQX = process.env.EMQX_DASHBOARD || 'http://localhost:18083';
const EMQX_USER = 'admin', EMQX_PASS = 'dev-emqx-admin';          // emqx.conf.tmpl dashboard.default_password (개발 전용)
const EMQX_API = 'site-console:dev-emqx-secret';                    // install/iiot-site 가 만드는 api_keys (개발 기본값)
const INSTALL = path.join(REPO, 'l35-dmz/spec04-site-stack/install');
const CA = path.join(REPO, 'shared/dev-pki/out/ca.crt');
const VEC = path.join(REPO, 'shared/spec00-contract/schemas/test-vectors/migrate');
const SAMPLES = path.join(__dirname, 'samples');
const E1 = 'DOC-EDGE-901', E2 = 'DOC-EDGE-902', LIVE = 'WELD-EDGE-013';
const WORK = fs.mkdtempSync(path.join(os.tmpdir(), 'site-cap-'));  // 키·CSR·CLI 세션 (Chromium이 읽지 않는 것만)
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const log = (...a) => console.log('[capture-site]', ...a);
fs.mkdirSync(OUT, { recursive: true });
const ONLY = process.env.ONLY ? new Set(process.env.ONLY.split(',')) : null;
const want = (name) => !ONLY || ONLY.has(name);

// ───────────────────────── 화면 도우미 ─────────────────────────
// 안쪽 스크롤 영역(본문, 서랍, 대화상자)이 다 보이도록 창 높이를 늘려서 찍는다 (옛 capture-screens.js와 같은 방식)
async function shot(page, name, { clip } = {}) {
  if (!want(name)) return;
  const file = path.join(OUT, name + '.png');
  // D4 표의 "동작" 열(500px)은 1440px에서 가로 스크롤 밖으로 잘린다 → D4만 창을 넓혀 찍는다
  const W = page.url().includes('/onboarding') ? 1900 : 1440;
  if (W !== 1440) { await page.setViewport({ width: W, height: 900, deviceScaleFactor: 1 }); await sleep(700); }
  const extra = await page.evaluate(() => Math.max(0, ...['.el-main', '.el-drawer__body', '.el-dialog__body', '.el-overlay-dialog']
    .flatMap((s) => [...document.querySelectorAll(s)]).filter((e) => e.offsetParent !== null || e.classList.contains('el-main'))
    .map((e) => e.scrollHeight - e.clientHeight)));
  const h = Math.min(900 + extra + 20, 7000);
  if (extra > 0) { await page.setViewport({ width: W, height: h, deviceScaleFactor: 1 }); await sleep(700); }
  if (clip) await page.screenshot({ path: file, clip });
  else await page.screenshot({ path: file, fullPage: true });
  if (extra > 0 || W !== 1440) { await page.setViewport({ width: 1440, height: 900, deviceScaleFactor: 1 }); await sleep(300); }
  log('PNG', name);
}
async function login(browser, role) {
  const ctx = await browser.createBrowserContext();
  const page = await ctx.newPage();
  await page.setViewport({ width: 1440, height: 900, deviceScaleFactor: 1 });
  await page.goto(BASE + '/login', { waitUntil: 'networkidle2' });
  const inputs = await page.$$('input');
  await inputs[0].type(role); await inputs[1].type(role);
  await Promise.all([page.waitForFunction(() => !location.pathname.startsWith('/login'), { timeout: 15000 }), page.keyboard.press('Enter')]);
  await sleep(1200);
  return { ctx, page };
}
async function go(page, route, wait = 2500) {
  await page.goto(`${BASE}/${route}`, { waitUntil: 'networkidle2', timeout: 30000 }).catch(() => {});
  await sleep(wait);
}
// 보이는 버튼 중 글자가 같은 것을 누른다. within: 그 글자가 든 표 행(tr) 안에서만 찾는다
async function click(page, text, { scope = 'button', within = null, exact = true, wait = 1500 } = {}) {
  const ok = await page.evaluate((scope, text, within, exact) => {
    let roots = [document];
    if (within) roots = [...document.querySelectorAll('tr')].filter((tr) => tr.innerText.includes(within) && tr.offsetParent !== null);
    for (const r of roots) {
      const el = [...r.querySelectorAll(scope)].filter((e) => e.offsetParent !== null && !e.disabled && !e.classList.contains('is-disabled'))
        .reverse().find((e) => (exact ? e.innerText.trim() === text : e.innerText.includes(text)));
      if (el) { el.click(); return true; }
    }
    return false;
  }, scope, text, within, exact);
  if (!ok) throw new Error(`누를 것을 찾지 못함: ${text}${within ? ' @' + within : ''}`);
  await sleep(wait);
}
async function msgbox(page, button = 'primary', wait = 2000) {   // ElMessageBox 의 확인(primary) 또는 취소
  await page.waitForSelector('.el-message-box', { visible: true, timeout: 8000 });
  await page.evaluate((b) => {
    const box = [...document.querySelectorAll('.el-message-box')].filter((e) => e.offsetParent !== null).pop();
    const btns = [...box.querySelectorAll('.el-message-box__btns button')];
    (b === 'primary' ? btns.find((x) => x.classList.contains('el-button--primary')) : btns.find((x) => !x.classList.contains('el-button--primary'))).click();
  }, button);
  await sleep(wait);
}
async function typeInBox(page, text) {
  await page.waitForSelector('.el-message-box__input input', { visible: true, timeout: 8000 });
  await page.type('.el-message-box__input input', text);
}
// el-input textarea(v-model)에 값을 넣는다. selector 범위 안의 첫 번째 보이는 textarea
async function setTextarea(page, scopeSel, value) {
  await page.evaluate((scopeSel, value) => {
    const ta = [...document.querySelectorAll(`${scopeSel} textarea`)].find((e) => e.offsetParent !== null);
    const setter = Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value').set;
    setter.call(ta, value);
    ta.dispatchEvent(new Event('input', { bubbles: true }));
  }, scopeSel, value);
  await sleep(600);
}
async function closeDrawer(page) {
  await page.evaluate(() => { const b = [...document.querySelectorAll('.el-drawer__close-btn')].find((e) => e.offsetParent !== null); if (b) b.click(); });
  await sleep(1200);
  if (await page.$('.el-message-box')) await msgbox(page, 'primary', 1200).catch(() => {});   // "저장하지 않은 변경" 확인
}
async function closeDialog(page, text = '확인하고 닫기') {
  await click(page, text, { wait: 1200 });
}
async function scrollMainTop(page) { await page.evaluate(() => document.querySelector('.el-main')?.scrollTo(0, 0)); }
async function hideToasts(page) { await page.evaluate(() => document.querySelectorAll('.el-message').forEach((e) => e.remove())); }

// 꾸러미 대화상자의 JSON을 읽어 토큰만 돌려주고, 화면의 토큰 값은 가린다 (스크린샷에 토큰이 남지 않게)
async function readAndMaskPack(page) {
  return page.evaluate(() => {
    const ta = [...document.querySelectorAll('.el-dialog textarea')].find((e) => e.offsetParent !== null);
    const json = ta.value;
    const token = JSON.parse(json).token;
    ta.value = json.replace(/("token"\s*:\s*")[^"]*(")/, '$1●●●●●●●●●●●● (가림: 문서용 캡처)$2');
    return token;
  });
}

// ───────────────────────── API·셸 도우미 ─────────────────────────
function sh(cmd, args, opts = {}) {
  const r = spawnSync(cmd, args, { encoding: 'utf8', ...opts });
  return { code: r.status, out: (r.stdout || '') + (r.stderr || '') };
}
function emqx(method, p) { return sh('curl', ['-s', '-o', '/dev/null', '-w', '%{http_code}', '-X', method, '-u', EMQX_API, `${EMQX}/api/v5${p}`]).out; }
function psql(sql) { return sh('docker', ['exec', 'iiot-site-postgres-1', 'psql', '-U', 'site', '-d', 'site_console', '-tAc', sql]).out.trim(); }
// 사용자마다 HOME을 나눠 세션 쿠키(~/.config/iiot-site/session.cookies)가 섞이지 않게 한다
function cli(user, args, input) {
  const home = path.join(WORK, 'home-' + user);
  fs.mkdirSync(home, { recursive: true });
  return sh(path.join(INSTALL, 'iiot-site'), args, { cwd: INSTALL, input, env: { ...process.env, HOME: home, IIOT_SITE_USER: user, IIOT_SITE_PASSWORD: user } });
}
// 일회용 엣지 정리: admin 삭제(인증서 폐기) → 삭제가 남긴 EMQX banned·콘솔 DB 행 제거. 운영 엣지는 대상이 아니다
function cleanup(ids = [E1, E2]) {
  for (const e of ids) {
    if (!/^DOC-EDGE-9\d\d$/.test(e)) throw new Error('정리 대상은 DOC-EDGE-9xx 뿐이다: ' + e);
    if (psql(`select count(*) from edge where edge_node_id='${e}'`) !== '0') log('삭제', e, cli('admin', ['edge', 'remove', e, '--yes']).out.trim());
    emqx('DELETE', `/banned/username/${e}`); emqx('DELETE', `/banned/clientid/edge-${e}`);
    psql(`delete from edge_ban where edge_node_id='${e}'`);
    psql(`delete from cert_event where edge_node_id='${e}'`);
    psql(`delete from cert where edge_node_id='${e}'`);
  }
}
const vec = (n) => fs.readFileSync(path.join(VEC, n), 'utf8');
const forEdge = (yaml, e) => yaml.replace(/edgeNodeId: [A-Z0-9-]+/, `edgeNodeId: ${e}`).replace(/ring: ring-\d+/, 'ring: ring-25');

// 터미널 출력 → PNG (tools/term2png.js)
function term(name, text, cols = 100, title = 'site-host — iiot-site') {
  const f = path.join(OUT, `.${name}.txt`);
  fs.writeFileSync(f, text);
  execFileSync('node', [path.join(TOOLS, 'term2png.js'), f, path.join(OUT, name + '.png'), '--cols', String(cols), '--title', title], { stdio: 'inherit' });
  fs.unlinkSync(f);
}
function transcript(steps) {   // [{user, args, show?}] → "$ ./iiot-site …" + 출력 + 종료 코드
  let txt = '';
  for (const s of steps) {
    if (s.note) { txt += `\x1b[90m# ${s.note}\x1b[0m\n`; continue; }
    const r = s.run ? s.run() : cli(s.user, s.args, s.input);
    const shown = s.show || `./iiot-site ${s.args.join(' ')}`;
    txt += `\x1b[32m${s.user ? s.user + '@site' : 'site'}\x1b[0m:\x1b[34minstall\x1b[0m$ ${shown}\n`;
    let out = r.out.replace(/\s+$/, '');
    if (s.filter) out = s.filter(out);
    txt += (out ? out + '\n' : '') + (s.exit === false ? '' : `\x1b[90m[종료 코드 ${r.code}]\x1b[0m\n`);
  }
  return txt;
}

// EST 등록·갱신 (C20). 토큰은 환경변수로만 넘기고 화면·파일에 남기지 않는다
function estScript(token) {
  const d = path.join(WORK, 'est');
  fs.mkdirSync(d, { recursive: true });
  const script = `
set -u; D=${d}; E=${E1}; URL=https://localhost:8443/.well-known/est
newkey() { mkdir -p "$D/$1"; openssl ecparam -name prime256v1 -genkey -noout 2>/dev/null | openssl pkcs8 -topk8 -nocrypt -out "$D/$1/k.pem"
  openssl req -new -key "$D/$1/k.pem" -subj "/CN=$E" -outform DER 2>/dev/null | base64 -w0 > "$D/$1/csr.b64"; }
tocert() { base64 -d "$D/$1/resp.b64" | openssl pkcs7 -inform DER -print_certs 2>/dev/null | sed -n '/BEGIN/,/END/p' > "$D/$1/c.crt"; }
newkey c1
code=$(curl -s -o "$D/c1/resp.b64" -w '%{http_code}' --cacert ${CA} -H "Authorization: Bearer $EST_TOKEN" -H 'Content-Type: application/pkcs10' --data-binary @"$D/c1/csr.b64" $URL/simpleenroll)
tocert c1
echo "simpleenroll (꾸러미 토큰)        → HTTP $code   $(openssl x509 -in $D/c1/c.crt -noout -subject -serial 2>/dev/null | tr '\\n' ' ')"
prev=c1
for i in 2 3 4 5; do newkey c$i
  code=$(curl -s -D "$D/c$i/h" -o "$D/c$i/resp.b64" -w '%{http_code}' --cacert ${CA} --cert $D/$prev/c.crt --key $D/$prev/k.pem -H 'Content-Type: application/pkcs10' --data-binary @"$D/c$i/csr.b64" $URL/simplereenroll)
  ra=$(grep -i '^retry-after:' "$D/c$i/h" | tr -d '\\r')
  if [ "$code" = 200 ]; then tocert c$i; echo "simplereenroll #$((i-1)) (mTLS, 이전 인증서) → HTTP $code   $(openssl x509 -in $D/c$i/c.crt -noout -serial)"; prev=c$i
  else echo "simplereenroll #$((i-1)) (mTLS, 이전 인증서) → HTTP $code   $ra   $(head -c 110 $D/c$i/resp.b64)"; fi
done`;
  return sh('bash', ['-c', script], { env: { ...process.env, EST_TOKEN: token } });
}

// ───────────────────────── 1. 화면 D1–D11 (역할별) ─────────────────────────
async function screens(browser) {
  // 로그인 화면
  {
    const ctx = await browser.createBrowserContext(); const page = await ctx.newPage();
    await page.setViewport({ width: 1440, height: 900, deviceScaleFactor: 1 });
    await page.goto(BASE + '/login', { waitUntil: 'networkidle2' }); await sleep(800);
    await shot(page, 'login'); await ctx.close();
  }
  // viewer: 대시보드, 버튼이 꺼진 화면들
  {
    const { ctx, page } = await login(browser, 'viewer');
    await go(page, 'dashboard'); await shot(page, 'D2-dashboard');
    await go(page, 'onboarding'); await shot(page, 'D4-viewer');
    await go(page, 'broker'); await shot(page, 'D5-viewer');
    await go(page, 'edges'); await shot(page, 'D3-viewer');
    await ctx.close();
  }
  // operator
  {
    const { ctx, page } = await login(browser, 'operator');
    await go(page, 'edges'); await shot(page, 'D3-edges');
    // 엣지 상세 + 메시지 흐름 추적 (WELD-EDGE-013: 켰다가 찍고 끈다)
    if (want('D3-detail-trace')) {
      await click(page, LIVE, { scope: '.el-link', wait: 3000 });
      await click(page, '추적 시작', { wait: 12000 });
      await hideToasts(page);
      await shot(page, 'D3-detail-trace');
      await click(page, '추적 중지', { wait: 1500 });
      await closeDrawer(page);
    }
    await go(page, 'onboarding'); await shot(page, 'D4-operator');
    await go(page, 'certs'); await shot(page, 'D7-certs');
    await click(page, '발급·갱신 이력', { scope: '.el-tabs__item', wait: 1500 }); await shot(page, 'D7-events');
    await click(page, '토큰', { scope: '.el-tabs__item', exact: false, wait: 1500 }); await shot(page, 'D7-tokens');
    await go(page, 'deploy'); await shot(page, 'D8-deploy');
    await go(page, 'drivers', 4000); await shot(page, 'D11-drivers');
    await click(page, '상세', { within: 'opcua', wait: 3000 }); await shot(page, 'D11-driver-detail');
    await closeDrawer(page);
    await click(page, '명령 링크', { scope: '.el-tabs__item', exact: false, wait: 1500 }); await shot(page, 'D11-cmdlinks');
    await click(page, '상세', { within: 'opcua', wait: 3000 }); await shot(page, 'D11-cmdlink-detail');
    await closeDrawer(page);
    await ctx.close();
  }
  // admin
  {
    const { ctx, page } = await login(browser, 'admin');
    await go(page, 'install', 3000); await shot(page, 'D1-install');
    await go(page, 'onboarding'); await shot(page, 'D4-admin');
    await go(page, 'broker', 4000); await shot(page, 'D5-broker');
    await go(page, 'bridge'); await shot(page, 'D6-bridge');
    await go(page, 'ext'); await shot(page, 'D9-ext');
    await go(page, 'alerts'); await shot(page, 'D10-alerts');
    await click(page, '감사 기록', { scope: '.el-tabs__item', wait: 2000 }); await shot(page, 'D10-audit');
    await ctx.close();
  }
}

// ───────────────────────── 2. 일회용 엣지로 온보딩·인증서 흐름 ─────────────────────────
async function flow(browser) {
  cleanup([E1]);
  const { ctx, page } = await login(browser, 'operator');
  await go(page, 'onboarding');
  // ① 엣지 등록
  await click(page, '엣지 등록');
  const dlg = '.el-dialog';
  await page.evaluate(() => {});
  const fields = await page.$$(`${dlg} .el-form-item input`);
  await fields[0].type(E1);                    // edge_node_id
  await fields[2].type('문서화');              // 담당 조직 (fields[1]은 링 선택, 기본 ring-25)
  await fields[3].type('매뉴얼 캡처용 일회용 엣지');
  await shot(page, 'flow-01-register');
  await click(page, '등록', { scope: '.el-dialog__footer button', wait: 2500 });
  await hideToasts(page);
  // ② 설정 편집: 시작 템플릿
  await click(page, '설정 편집', { within: E1, wait: 3500 });
  await shot(page, 'flow-02-config-template');
  // ③ 스키마 위반 설정 → 검증
  await setTextarea(page, '.el-drawer', fs.readFileSync(path.join(SAMPLES, 'doc-edge-bad.yaml'), 'utf8'));
  await click(page, '검증', { wait: 3000 });
  await hideToasts(page);
  await shot(page, 'flow-03-validate-errors');
  // ④ 장치·태그 표
  await click(page, '장치·태그 표', { scope: '.el-tabs__item', wait: 1500 });
  await shot(page, 'flow-04-device-table');
  await click(page, 'YAML', { scope: '.el-tabs__item', wait: 800 });
  // ⑤ 계약 1.x 설정 → 2.0으로 변환 (변환 실패가 있는 예, 없는 예)
  await setTextarea(page, '.el-drawer', forEdge(vec('002-modbus-lora-drivers.in.yaml'), E1));
  await scrollMainTop(page);
  await page.evaluate(() => document.querySelector('.el-drawer__body')?.scrollTo(0, 0));
  await shot(page, 'flow-05-v1-banner');
  await click(page, '2.0으로 변환', { wait: 3000 });
  await shot(page, 'flow-06-migrate-problems');
  await click(page, '닫기', { scope: '.el-dialog__footer button', wait: 1000 });
  await setTextarea(page, '.el-drawer', forEdge(vec('001-opcua-cmd.in.yaml'), E1));
  await click(page, '2.0으로 변환', { wait: 3000 });
  await shot(page, 'flow-07-migrate-ok');
  await click(page, '변환 결과 저장', { scope: '.el-dialog__footer button', wait: 800 });
  await msgbox(page, 'primary', 3500);
  await hideToasts(page);
  await shot(page, 'flow-08-config-saved');
  await closeDrawer(page);
  // ⑥ 등록 코드 (짧은 임시 번호) → 목록의 등록 대기 → 이력의 등록 코드 표
  await click(page, '등록 코드', { within: E1, wait: 3000 });
  await hideToasts(page);
  await shot(page, 'flow-09a-enroll-code');
  await closeDialog(page);
  await sleep(1500);
  await click(page, '이력', { within: E1, wait: 2500 });
  await shot(page, 'flow-09b-code-history');
  await page.evaluate(() => { const b = [...document.querySelectorAll('.el-dialog__headerbtn')].find((e) => e.offsetParent !== null); if (b) b.click(); });
  await sleep(1200);
  // ⑥-2 등록 꾸러미 (토큰은 가린다). 쓰지 않은 코드가 있어 "이전 토큰은 무효" 확인이 먼저 뜬다
  await click(page, '등록 꾸러미', { within: E1, wait: 1500 });
  if (await page.$('.el-message-box')) await msgbox(page, 'primary', 3000);
  const token = await readAndMaskPack(page);
  await hideToasts(page);
  await shot(page, 'flow-09-enroll-pack');
  await closeDialog(page);
  await sleep(1500);
  await shot(page, 'flow-10-pending');
  // ⑦ EST 등록 + 갱신 4번 (4번째 429) — 엣지 C15가 하는 일을 openssl·curl로 흉내
  const est = estScript(token);
  term('cli-est-renew-limit', `\x1b[90m# 등록 꾸러미 토큰으로 ${E1} 인증서 발급 → 같은 엣지가 1시간 안에 갱신을 4번 시도 (C20 갱신 횟수 제한)\x1b[0m\n` + est.out, 150, 'edge-host — openssl + curl (C15 대신)');
  await go(page, 'onboarding'); await shot(page, 'flow-11-used');
  await go(page, 'certs'); await click(page, '발급·갱신 이력', { scope: '.el-tabs__item', wait: 1500 }); await shot(page, 'flow-12-cert-events');
  await go(page, 'onboarding');
  // ⑧ 엣지 폐기 (사유 입력)
  await click(page, '폐기', { within: E1, wait: 1000 });
  await typeInBox(page, 'PC 분실 (문서 캡처 예시)');
  await shot(page, 'flow-13-revoke-reason');
  await msgbox(page, 'primary', 2500);
  await shot(page, 'flow-14-revoked-banned');
  await hideToasts(page);
  await emqxBanned(browser);
  // ⑨ 재발급
  await click(page, '재발급', { within: E1, wait: 1000 });
  await shot(page, 'flow-15-reissue-confirm');
  await msgbox(page, 'primary', 3000);
  await readAndMaskPack(page);
  await hideToasts(page);
  await shot(page, 'flow-16-reissue-pack');
  await closeDialog(page);
  // operator에게는 삭제가 꺼져 있다 → admin으로 삭제
  await ctx.close();
  const a = await login(browser, 'admin');
  await go(a.page, 'onboarding');
  await click(a.page, '삭제', { within: E1, wait: 1000 });
  await shot(a.page, 'flow-17-delete-confirm');
  await msgbox(a.page, 'primary', 3000);
  await go(a.page, 'alerts'); await click(a.page, '감사 기록', { scope: '.el-tabs__item', wait: 1500 });
  await a.page.evaluate(() => { const i = [...document.querySelectorAll('.el-main input')].find((e) => e.placeholder === '동작'); if (i) i.focus(); });
  await a.page.keyboard.type('DOC-EDGE-901'); await a.page.keyboard.press('Enter'); await sleep(2000);
  await shot(a.page, 'flow-18-audit');
  await a.ctx.close();
  cleanup([E1]);
}

// ───────────────────────── 3. EMQX 대시보드 (조회만) ─────────────────────────
async function emqxLogin(browser) {
  const ctx = await browser.createBrowserContext(); const page = await ctx.newPage();
  await page.setViewport({ width: 1440, height: 900, deviceScaleFactor: 1 });
  await page.goto(EMQX + '/', { waitUntil: 'networkidle2' });
  const ins = await page.$$('input'); await ins[0].type(EMQX_USER); await ins[1].type(EMQX_PASS); await page.keyboard.press('Enter');
  await sleep(4000);
  return { ctx, page };
}
async function emqxMenu(page, text) {
  await page.evaluate((t) => { const el = [...document.querySelectorAll('.el-menu-item, .el-sub-menu__title, a')].find((e) => e.innerText.trim() === t); if (el) el.click(); }, text);
  await sleep(3500);
}
async function emqxBanned(browser) {
  const { ctx, page } = await emqxLogin(browser);
  await emqxMenu(page, 'Access Control'); await emqxMenu(page, 'Banned Clients');
  await shot(page, 'emqx-banned');
  await ctx.close();
}
async function emqxScreens(browser) {
  const { ctx, page } = await emqxLogin(browser);
  await emqxMenu(page, 'Monitoring'); await emqxMenu(page, 'Clients');
  await shot(page, 'emqx-clients');
  await emqxMenu(page, 'Management'); await emqxMenu(page, 'Listeners');
  await shot(page, 'emqx-listeners');
  await emqxMenu(page, 'Access Control'); await emqxMenu(page, 'Authorization');
  await shot(page, 'emqx-authz');
  await ctx.close();
}

// ───────────────────────── 4. iiot-site 명령 (터미널 캡처) ─────────────────────────
function cliShots() {
  cleanup([E2]);
  const bad = path.join(WORK, 'bad.yaml'), v1 = path.join(WORK, 'v1.yaml'), pack = path.join(WORK, 'pack.json');
  fs.writeFileSync(bad, fs.readFileSync(path.join(SAMPLES, 'doc-edge-bad.yaml'), 'utf8').replace(/DOC-EDGE-901/g, E2));
  fs.writeFileSync(v1, forEdge(vec('001-opcua-cmd.in.yaml'), E2));
  const usage = sh(path.join(INSTALL, 'iiot-site'), ['-h'], { cwd: INSTALL });
  term('cli-usage', `\x1b[32msite\x1b[0m:\x1b[34minstall\x1b[0m$ ./iiot-site -h\n${usage.out}`, 112);
  term('cli-status', transcript([{ user: null, args: ['status'] }]), 150);
  term('cli-edge-help', transcript([{ user: 'operator', args: ['edge', '-h'], filter: (o) => o.split('\n').slice(9).join('\n') }]), 112);
  term('cli-edge-list', transcript([
    { user: 'operator', args: ['edge', 'whoami'] },
    { user: 'operator', args: ['edge', 'list'] },
    { user: 'operator', args: ['edge', 'show', LIVE] },
  ]), 104);
  term('cli-catalog', transcript([
    { user: 'operator', args: ['edge', 'driver', 'list'] },
    { user: 'operator', args: ['cmdlink', 'list'] },
    { user: 'operator', args: ['cmdlink', 'show', 'opcua'] },
  ]), 112);
  // 브리지의 data/ack·백필·HA 블록 (D6 화면에는 아직 나오지 않아 API·지표로 본다)
  const jar = path.join(WORK, 'api.cookies');
  sh('curl', ['-s', '-c', jar, '-H', 'Content-Type: application/json', '-d', '{"username":"viewer","password":"viewer"}', `${BASE}/api/auth/login`]);
  term('cli-bridge-status', transcript([
    { user: 'viewer', show: "curl -s -b cookies http://localhost:3001/api/bridge/status | jq '{role, ha, dataAck, backfill}'",
      run: () => sh('bash', ['-c', `curl -s -b ${jar} ${BASE}/api/bridge/status | python3 -c "import json,sys; d=json.load(sys.stdin); print(json.dumps({k: d.get(k) for k in ('role','ha','dataAck','backfill')}, indent=2, ensure_ascii=False))"`]), exit: false },
    { user: 'admin', show: "docker exec iiot-site-bridge-1 curl -s localhost:8081/actuator/prometheus | grep -E 'data_ack|backfill|leader|without_birth|state_online'",
      run: () => sh('bash', ['-c', `docker exec iiot-site-bridge-1 curl -s localhost:8081/actuator/prometheus | grep -E '^iiot_bridge_(data_ack|backfill|leader|ddata_without|state_online)' | sed -E 's/component="bridge",instance="[^"]*",//'`]), exit: false },
  ]), 112);
  term('cli-onboard', transcript([
    { user: 'operator', args: ['edge', 'add', E2, '--ring', 'ring-25', '--org', '문서화'] },
    { user: 'operator', args: ['edge', 'config', 'put', E2, '-f', bad], show: `./iiot-site edge config put ${E2} -f edge-config.yaml` },
    { user: 'operator', args: ['edge', 'publish', E2] },
  ]), 112);
  term('cli-migrate', transcript([
    { user: 'operator', args: ['edge', 'config', 'put', E2, '-f', v1], show: `./iiot-site edge config put ${E2} -f old-v1.yaml` },
    { user: 'operator', args: ['edge', 'config', 'migrate', E2], filter: (o) => { const l = o.split('\n'); return l.length > 16 ? l.slice(0, 14).join('\n') + '\n  … (이하 생략)' : o; } },
    { user: 'operator', args: ['edge', 'config', 'migrate', E2, '--apply'] },
    { user: 'operator', args: ['edge', 'validate', E2] },
  ]), 112);
  // 등록 코드: 발급 → 엣지가 하는 교환을 curl 로 (토큰은 가린다). 코드는 일회용 엣지의 것이고 엣지와 함께 지워진다
  let issued = '';
  term('cli-code', transcript([
    { user: 'operator', args: ['edge', 'code', E2], filter: (o) => { issued = (o.match(/등록 코드\s+([A-Z0-9-]+)/) || [])[1] || ''; return o; } },
    { note: '엣지의 iiot-agent enroll --site 가 하는 일: 코드를 C20 에 내고 등록 꾸러미를 받는다 (토큰은 가림)' },
    { user: 'operator', show: `curl -s --cacert ca.crt -d '{"code":"…"}' https://est.p03.local:8443/.well-known/iiot/enroll-pack`,
      run: () => sh('bash', ['-c', `curl -s --cacert ${CA} -H 'Content-Type: application/json' -d '{"code":"${issued}"}' https://localhost:8443/.well-known/iiot/enroll-pack | python3 -c "import json,sys;p=json.load(sys.stdin);p['token']='●●●● (가림)' if 'token' in p else None;print(json.dumps(p,ensure_ascii=False,indent=2))"`]), exit: false },
    { user: 'operator', args: ['edge', 'list'], filter: (o) => o.split('\n').filter((l, i) => i === 0 || l.includes(E2)).join('\n') },
  ]), 128);
  term('cli-pack-revoke', transcript([
    { user: 'operator', args: ['edge', 'pack', E2, '-o', pack], show: `./iiot-site edge pack ${E2} -o pack.json` },
    { user: 'operator', run: () => sh('bash', ['-c', `cd ${WORK} && ls -l pack.json | cut -d' ' -f1,5- && python3 -c "import json;p=json.load(open('pack.json'));p['token']='●●●● (가림)';print(json.dumps(p,ensure_ascii=False))"`]), show: 'ls -l pack.json; (토큰을 가리고 내용 보기)', exit: false },
    { user: 'operator', args: ['edge', 'list'], filter: (o) => o.split('\n').filter((l, i) => i === 0 || l.includes(E2)).join('\n') },
    { user: 'operator', args: ['edge', 'revoke', E2, '--reason', '문서 캡처 예시'] },
    { user: 'operator', args: ['edge', 'list'], filter: (o) => o.split('\n').filter((l, i) => i === 0 || l.includes(E2)).join('\n') },
    { user: 'operator', args: ['edge', 'remove', E2, '--yes'] },
    { user: 'admin', args: ['edge', 'login', '--user', 'admin', '--password-stdin'], input: 'admin\n' },
    { user: 'admin', args: ['edge', 'remove', E2, '--yes'] },
  ]), 112);
  fs.rmSync(pack, { force: true });
  cleanup([E2]);
}

(async () => {
  const what = process.argv[2] || 'all';
  const browser = await launch();
  try {
    if (['screens', 'all'].includes(what)) await screens(browser);
    if (['flow', 'all'].includes(what)) await flow(browser);
    if (['emqx', 'all'].includes(what)) await emqxScreens(browser);
    if (['cli', 'all'].includes(what)) cliShots();
  } catch (e) {
    console.error('CAPTURE FAILED', e);
    process.exitCode = 1;
  } finally {
    await browser.close();
    try { cleanup(); } catch (e) { console.error('정리 실패', e); }
    fs.rmSync(WORK, { recursive: true, force: true });
    const ban = sh('curl', ['-s', '-u', EMQX_API, `${EMQX}/api/v5/banned`]).out;
    log('EMQX banned 남은 것:', ban);
  }
})();
