// 터미널 출력(ANSI 색 포함) → PNG 스크린샷. 사용: node term2png.js <입력.txt|-> <출력.png> [--cols 80] [--title 창제목]
// 엣지 CLI(iiot-agent ui --once, status 등)를 문서용 이미지로 만든다. 입력은 `script`나 `docker exec`로 받은 출력 그대로.
const fs = require('fs');
const { launch } = require('./common');
const [, , input, output, ...rest] = process.argv;
if (!input || !output) { console.error('사용: node term2png.js <입력.txt|-> <출력.png> [--cols 80] [--title 제목]'); process.exit(2); }
const opt = (k, d) => { const i = rest.indexOf(k); return i >= 0 ? rest[i + 1] : d; };
const cols = parseInt(opt('--cols', '80'), 10);
const title = opt('--title', 'edge-host — iiot-agent');
const raw = fs.readFileSync(input === '-' ? 0 : input, 'utf8').replace(/\r/g, '');

const PAL = ['#2e3436', '#cc0000', '#4e9a06', '#c4a000', '#3465a4', '#75507b', '#06989a', '#d3d7cf'];
const BRIGHT = ['#555753', '#ef2929', '#8ae234', '#fce94f', '#729fcf', '#ad7fa8', '#34e2e2', '#eeeeec'];
const esc = s => s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
// 동아시아 '애매한 폭' 글자(─ ● ▶ · … ↑↓ ▏ 등)는 터미널에서 1칸이지만 CJK 글꼴은 2칸으로 그린다.
// 1칸 상자에 가둬 표 정렬이 터미널과 같게 한다.
const NARROW = /([\u00b7\u2013\u2014\u2026\u2190-\u21ff\u2500-\u25ff])/g;
const escT = s => esc(s).replace(NARROW, '<span class="n">$1</span>');
function ansiToHtml(text) {
  let out = '', st = { fg: null, bg: null, bold: false, rev: false }, open = false;
  // 커서 이동·화면 지우기 같은 제어 순서는 버린다
  text = text.replace(/\x1b\[[0-9;?]*[ABCDHJKfhlsu]/g, '').replace(/\x1b\][^\x07]*\x07/g, '');
  for (const part of text.split(/(\x1b\[[0-9;]*m)/)) {
    const m = part.match(/^\x1b\[([0-9;]*)m$/);
    if (!m) { out += escT(part); continue; }
    for (const c of (m[1] || '0').split(';').map(Number)) {
      if (c === 0) st = { fg: null, bg: null, bold: false, rev: false };
      else if (c === 1) st.bold = true; else if (c === 22) st.bold = false;
      else if (c === 7) st.rev = true; else if (c === 27) st.rev = false;
      else if (c >= 30 && c <= 37) st.fg = PAL[c - 30]; else if (c >= 90 && c <= 97) st.fg = BRIGHT[c - 90]; else if (c === 39) st.fg = null;
      else if (c >= 40 && c <= 47) st.bg = PAL[c - 40]; else if (c >= 100 && c <= 107) st.bg = BRIGHT[c - 100]; else if (c === 49) st.bg = null;
    }
    if (open) out += '</span>';
    let fg = st.fg || '#e6edf3', bg = st.bg || 'transparent';
    if (st.rev) { const t = fg; fg = st.bg || '#0d1117'; bg = t; }
    out += `<span style="color:${fg};background:${bg};${st.bold ? 'font-weight:700;' : ''}">`; open = true;
  }
  return out + (open ? '</span>' : '');
}

(async () => {
  const html = `<!doctype html><html><head><meta charset="utf-8"><style>
  body { margin:0; background:#ffffff; padding:16px; display:inline-block; }
  .win { border-radius:8px; overflow:hidden; box-shadow:0 2px 10px rgba(0,0,0,.25); display:inline-block; }
  .bar { background:#30363d; color:#c9d1d9; font:12px 'Noto Sans CJK KR',sans-serif; padding:6px 12px; }
  .bar b { display:inline-block; width:10px; height:10px; border-radius:50%; margin-right:5px; }
  pre { margin:0; background:#0d1117; color:#e6edf3; padding:12px 14px; font:13px/1.35 'Noto Sans Mono CJK KR','DejaVu Sans Mono',monospace; white-space:pre; width:${cols}ch; }
  .n { display:inline-block; width:0.5em; overflow:hidden; text-align:center; vertical-align:top; font-family:'DejaVu Sans Mono',monospace; }
  </style></head><body><div class="win"><div class="bar"><b style="background:#ff5f56"></b><b style="background:#ffbd2e"></b><b style="background:#27c93f"></b>&nbsp;${esc(title)}</div><pre>${ansiToHtml(raw)}</pre></div></body></html>`;
  const browser = await launch();
  try {
    const page = await browser.newPage();
    await page.setViewport({ width: 1600, height: 1000, deviceScaleFactor: 2 });
    await page.setContent(html, { waitUntil: 'networkidle0' });
    await page.evaluate(async () => { await document.fonts.ready; });
    const el = await page.$('.win');
    await el.screenshot({ path: output });
  } finally { await browser.close(); }
  console.log('PNG:', output);
})().catch(e => { console.error(e); process.exit(1); });
