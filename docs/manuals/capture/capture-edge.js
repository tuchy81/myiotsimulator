// 엣지 운영 매뉴얼용 브라우저 캡처: 엣지 쌍의 설비 호스트 시뮬레이터 화면 (명령 로그, 설비 목록, 장애 주입).
// 사용: node docs/manuals/capture/capture-edge.js [시뮬레이터 주소]   (기본 http://localhost:8191, edges.sh 쌍 1)
// 조회만 한다. 장애를 걸거나 명령을 보내는 버튼은 누르지 않는다.
const path = require('path');
const { launch } = require('../tools/common');

const BASE = process.argv[2] || 'http://localhost:8191';
const OUT = path.join(__dirname, '..', 'img', 'edge');

async function shot(page, hash, file, opts = {}) {
  await page.goto(`${BASE}/#${hash}`, { waitUntil: 'networkidle0' });
  await new Promise(r => setTimeout(r, opts.wait || 2500));
  const target = path.join(OUT, file);
  if (opts.clipFirstCards) {
    // 위에서부터 카드 n개만 (1 = 명령 로그)
    const box = await page.evaluate(n => {
      const cards = [...document.querySelectorAll('.card')].slice(0, n);
      if (!cards.length) return null;
      const a = cards[0].getBoundingClientRect(), b = cards[cards.length - 1].getBoundingClientRect();
      return { x: 0, y: Math.max(0, a.top - 70), width: document.documentElement.clientWidth, height: b.bottom - a.top + 80 };
    }, opts.clipFirstCards);
    await page.screenshot({ path: target, clip: box || undefined, fullPage: !box });
  } else {
    await page.screenshot({ path: target, fullPage: !!opts.full });
  }
  console.log('PNG:', target);
}

(async () => {
  const browser = await launch();
  try {
    const page = await browser.newPage();
    await page.setViewport({ width: 1600, height: 900, deviceScaleFactor: 1.5 });
    await shot(page, '/commands', 'sim-commands.png', { clipFirstCards: 1, wait: 3000 });
    await page.setViewport({ width: 1440, height: 900, deviceScaleFactor: 1.5 });
    await shot(page, '/plcs', 'sim-plcs.png', { clipFirstCards: 2 });
  } finally {
    await browser.close();
  }
})().catch(e => { console.error(e); process.exit(1); });
