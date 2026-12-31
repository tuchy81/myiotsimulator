// 매뉴얼 도구 공용: 시스템 Chromium 실행. CHROME 환경변수로 실행 파일을 바꿀 수 있다.
const puppeteer = require('puppeteer-core');
const fs = require('fs');

function chromePath() {
  if (process.env.CHROME) return process.env.CHROME;
  for (const p of ['/usr/bin/chromium-browser', '/snap/bin/chromium', '/usr/bin/chromium', '/usr/bin/google-chrome'])
    if (fs.existsSync(p)) return p;
  throw new Error('Chromium을 찾지 못했다. CHROME=/경로 로 지정한다');
}

async function launch() {
  return puppeteer.launch({ executablePath: chromePath(), headless: true,
    args: ['--no-sandbox', '--disable-gpu', '--font-render-hinting=none'] });
}

module.exports = { launch };
