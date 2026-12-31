// Markdown 매뉴얼 → PDF. 사용: node md2pdf.js <입력.md> <출력.pdf> [--title 제목]
// 이미지 경로는 md 파일 기준 상대 경로로 둔다. 표·코드·mermaid 없는 순수 Markdown을 가정한다.
// 글꼴: Noto Sans CJK KR (fonts-noto-cjk). 머리말에 문서 제목, 꼬리말에 쪽 번호.
const fs = require('fs'), path = require('path');
const { marked } = require('marked');
const { launch } = require('./common');

const [, , input, output, ...rest] = process.argv;
if (!input || !output) { console.error('사용: node md2pdf.js <입력.md> <출력.pdf> [--title 제목]'); process.exit(2); }
const ti = rest.indexOf('--title');
const md = fs.readFileSync(input, 'utf8');
const title = ti >= 0 ? rest[ti + 1] : (md.match(/^#\s+(.+)$/m) || [, path.basename(input)])[1];

const css = `
@page { size: A4; margin: 18mm 15mm 18mm 15mm; }
body { font-family: 'Noto Sans CJK KR', 'Noto Sans KR', sans-serif; font-size: 10pt; line-height: 1.55; color: #1f2328; }
h1 { font-size: 20pt; border-bottom: 2px solid #1f6feb; padding-bottom: 4pt; margin-top: 0; }
h2 { font-size: 14pt; border-bottom: 1px solid #d0d7de; padding-bottom: 2pt; margin-top: 18pt; page-break-after: avoid; }
h3 { font-size: 12pt; margin-top: 14pt; page-break-after: avoid; }
h4 { font-size: 10.5pt; page-break-after: avoid; }
table { border-collapse: collapse; width: 100%; margin: 6pt 0; font-size: 9pt; page-break-inside: auto; }
tr { page-break-inside: avoid; }
th, td { border: 1px solid #d0d7de; padding: 3pt 5pt; vertical-align: top; text-align: left; }
th { background: #f6f8fa; }
code { font-family: 'Noto Sans Mono CJK KR', 'DejaVu Sans Mono', monospace; font-size: 8.8pt; background: #f6f8fa; padding: 0 2pt; border-radius: 3px; }
pre { background: #f6f8fa; border: 1px solid #d0d7de; border-radius: 4px; padding: 6pt 8pt; overflow-wrap: anywhere; white-space: pre-wrap; page-break-inside: avoid; }
pre code { background: none; padding: 0; font-size: 8.3pt; }
img { max-width: 100%; border: 1px solid #d0d7de; border-radius: 4px; margin: 4pt 0; page-break-inside: avoid; }
blockquote { border-left: 3px solid #d0d7de; margin: 6pt 0; padding: 2pt 10pt; color: #57606a; }
a { color: #0969da; text-decoration: none; }
.cover { page-break-after: always; display: flex; flex-direction: column; justify-content: center; height: 230mm; }
.cover h1 { font-size: 28pt; border: none; }
.cover .meta { color: #57606a; font-size: 11pt; }
`;

(async () => {
  const body = marked.parse(md, { gfm: true });
  const base = 'file://' + path.resolve(path.dirname(input)) + '/';
  const date = new Date().toISOString().slice(0, 10);
  const html = `<!doctype html><html lang="ko"><head><meta charset="utf-8"><base href="${base}"><title>${title}</title><style>${css}</style></head>
<body><div class="cover"><h1>${title}</h1><div class="meta">IIoT 표준 플랫폼 (가칭 IREX) · 계약 2.0 · ${date}</div></div>${body}</body></html>`;
  const tmp = path.join(path.dirname(path.resolve(input)), `.${path.basename(input)}.print.html`);
  fs.writeFileSync(tmp, html);
  const browser = await launch();
  try {
    const page = await browser.newPage();
    await page.goto('file://' + tmp, { waitUntil: 'networkidle0' });
    await page.evaluate(async () => { await document.fonts.ready; });
    await page.pdf({ path: output, format: 'A4', printBackground: true, displayHeaderFooter: true,
      headerTemplate: `<div style="font-size:7pt;color:#8c959f;width:100%;padding:0 15mm;font-family:'Noto Sans CJK KR'">${title}</div>`,
      footerTemplate: `<div style="font-size:7pt;color:#8c959f;width:100%;text-align:center;font-family:'Noto Sans CJK KR'"><span class="pageNumber"></span> / <span class="totalPages"></span></div>`,
      margin: { top: '18mm', bottom: '18mm', left: '15mm', right: '15mm' } });
  } finally {
    await browser.close();
    fs.unlinkSync(tmp);
  }
  console.log('PDF:', output);
})().catch(e => { console.error(e); process.exit(1); });
