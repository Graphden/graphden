// Feed the lessons array from /api/tour on stdin. Chromium uses an isolated
// secure origin and the actual editor renderer, without touching editor state.
const {chromium} = require('playwright');
const path = require('node:path');
const fs = require('node:fs');

async function checkCopies(lessons) {
  const browser = await chromium.launch();
  try {
    const page = await browser.newPage({permissions: ['clipboard-read', 'clipboard-write']});
    await page.route('http://localhost/', route => route.fulfill({contentType: 'text/html', body: '<main></main>'}));
    await page.goto('http://localhost/');
    await page.addScriptTag({path: path.resolve(__dirname, '../../resources/packages/app/editor/editor-execute.js')});
    const channel = await page.evaluate(() => {
      const host = document.querySelector('main');
      host.innerHTML = '<div class="execute-result-scalar"></div>';
      const text = crypto.randomUUID();
      host.firstChild.textContent = text;
      markSuccessfulRun(host, crypto.randomUUID());
      return text;
    });
    await page.getByRole('button', {name: 'Copy result'}).click();
    await page.getByRole('button', {name: 'Copied', exact: true}).waitFor();
    if (await page.evaluate(() => navigator.clipboard.readText()) !== channel) throw Error('Run result copy mismatch');
    await page.addScriptTag({path: path.resolve(__dirname, '../../resources/packages/app/editor/editor-tour.js')});
    return await page.evaluate(async course => {
      const result = {lessons: 0, steps: 0, copies: 0};
      const body = document.querySelector('main');
      for (const lesson of course) {
        if (!lesson.steps?.length) continue;
        result.lessons++;
        for (const step of lesson.steps) {
          result.steps++;
          body.replaceChildren();
          _tourRenderBody(body, step.body);
          const context = lesson.id + ' ' + step.title;
          const values = [...step.body.matchAll(/`([^`\n]+)`/g)].map(m => m[1]);
          const buttons = body.querySelectorAll('.gd-tour-copy');
          if (values.length !== buttons.length) throw Error(context + ' missing copy button');
          for (const [i, button] of buttons.entries()) {
            await navigator.clipboard.writeText('');
            button.click();
            const copied = await navigator.clipboard.readText();
            if (copied !== values[i] || button.querySelector('.gd-tour-copy-text').textContent !== copied
                || button.getAttribute('aria-label') !== 'Copy to clipboard: ' + copied) {
              throw Error(context + ' copy mismatch at ' + i);
            }
            result.copies++;
          }
        }
      }
      if (!result.copies) throw Error('Empty copy audit');
      return result;
    }, lessons);
  } finally {
    await browser.close();
  }
}

checkCopies(JSON.parse(fs.readFileSync(0, 'utf8'))).then(console.log);
