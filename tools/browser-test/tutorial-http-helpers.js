// Finite-host walkthrough helpers. Cleanup records proposed UUIDs before the
// POST response, so a lost response cannot leave an untracked publication.
const {assert} = require('./edit-test-helpers');
const {
  waitTourTitle, clickTourButton, filterAndSelect, extendViaRowActions,
  changeTourInput, openRowActionsFor, openTutorialCatalog,
} = require('./tutorial-tour-helpers');

// The list API is branch-scoped. Confirm Stop before Finish deletes that
// branch. Leave unresolved UUIDs in the ledger for the failure cleanup.
const publicationChecks = new WeakMap();
async function confirmStoppedPublications(page) {
  const verify = publicationChecks.get(page);
  if (!verify) throw new Error('Missing publication tracker');
  await verify(false);
}

function trackPublications(page, {requestFactory = options => require('playwright').request.newContext(options)} = {}) {
  const receipts = new Map();
  const allowedHeaders = new Set(['authorization', 'cookie', 'x-graphden-org',
    'x-graphden-branch', 'x-csrf-token']);
  const record = request => {
    const url = new URL(request.url());
    if (request.method() !== 'POST' || url.pathname !== '/api/http-host') return;
    const id = request.postDataJSON()?.['create-id'];
    if (!id || receipts.has(id)) return;
    // Capture the actual creation principal/route before any return navigation.
    // Keep credentials only in memory; an isolated transport cannot inherit a
    // later browser account's cookies or depend on its transient JS realm.
    receipts.set(id, request.allHeaders().then(all => ({id, origin: url.origin,
      headers: Object.fromEntries(Object.entries(all).filter(([name]) => allowedHeaders.has(name.toLowerCase())))
    })));
  };
  page.on('request', record);
  const verify = async remove => {
    for (const pending of receipts.values()) {
      const {id, origin, headers} = await pending;
      assert(headers.authorization || headers.cookie, 'publication cleanup retains its creation authentication');
      const {ignoreHTTPSErrors} = require('./handler-preview-test-options').handlerPreviewTestOptions();
      const transport = await requestFactory({extraHTTPHeaders: headers,
        storageState: {cookies: [], origins: []}, ignoreHTTPSErrors: !!ignoreHTTPSErrors});
      try {
        if (remove) {
          const removed = await transport.delete(origin + '/api/http-host/' + encodeURIComponent(id));
          const body = await removed.json();
          assert(removed.ok() && body.ok === true, 'exact publication cleanup succeeded: ' + id);
        }
        const response = await transport.get(origin + '/api/http-host');
        const after = await response.json();
        assert(response.ok() && after.ok === true && Array.isArray(after.publications)
          && !after.publications.some(row => row.id === id), 'exact publication absence confirmed: ' + id);
        receipts.delete(id);
      } finally { await transport.dispose(); }
    }
  };
  publicationChecks.set(page, verify);
  return async () => {
    page.off('request', record);
    publicationChecks.delete(page);
    await verify(true);
  };
}

async function openHttpHost(page, name) {
  await openRowActionsFor(page, name, 90000, {root: true});
  const button = '.row-actions-popover [data-action="http-host"]';
  await page.waitForSelector(button, {state: 'visible', timeout: 15000});
  await page.dispatchEvent(button, 'click');
  await page.waitForSelector('.http-host-popover.visible', {timeout: 15000});
}

async function createPublication(page, name, body) {
  await waitTourTitle(page, 'Open text-ok-response');
  await filterAndSelect(page, 'text-ok-response', 'text-ok-response');
  await waitTourTitle(page, 'Make your own handler');
  await extendViaRowActions(page, name, 'text-ok-response');
  await waitTourTitle(page, 'Set the response', 150000);
  await changeTourInput(page, name, 'body', 'Bind', body);
  await waitTourTitle(page, 'Open HTTP publication', 150000);
  await openHttpHost(page, name);
  await waitTourTitle(page, 'Publish for 30 minutes');
  const publish = '.http-host-popover.visible [data-http-host-publish]';
  await page.waitForSelector(publish + ':not([disabled])', {timeout: 15000});
  await page.dispatchEvent(publish, 'click');
  const link = '.http-host-popover.visible [data-http-host-url]:not([hidden])';
  await page.waitForSelector(link, {timeout: 30000});
  const url = await page.getAttribute(link, 'href');
  const address = new URL(url);
  assert(['http:', 'https:'].includes(address.protocol) && !address.username && !address.password,
    'publication uses a configured HTTP/TLS origin');
  if (process.env.GRAPHDEN_PREVIEW_TEST_TLS === '1') {
    assert(address.protocol === 'https:' && address.hostname.endsWith('.gdcloud-candidate.localhost'),
      'isolated candidate publication uses its actual HTTPS apps origin');
  }
  return url;
}

async function openPublicResponse(page, url, expected, clickLink = false) {
  let external;
  if (clickLink) {
    [external] = await Promise.all([
      page.waitForEvent('popup'),
      page.dispatchEvent('.http-host-popover.visible [data-http-host-url]', 'click'),
    ]);
    await external.waitForLoadState('domcontentloaded');
  } else {
    external = await page.context().newPage();
    const response = await external.goto(url);
    assert(response.status() === 200, 'real public request succeeded');
  }
  assert((await external.locator('body').innerText()).trim() === expected,
    'public tab received the handler response: ' + expected);
  return external;
}

async function stopPublication(page, name, external) {
  await filterAndSelect(page, name, name);
  await waitTourTitle(page, 'Revoke the public URL');
  await openHttpHost(page, name);
  const stop = '.http-host-popover.visible [data-http-host-stop]:not([disabled])';
  await page.waitForSelector(stop, {timeout: 15000});
  await page.dispatchEvent(stop, 'click');
  await waitTourTitle(page, 'Verify the URL stopped');
  const response = await external.reload();
  assert(response.status() === 404, 'same public URL stops executing after Stop');
  await confirmStoppedPublications(page);
}

async function startHttpLesson(page, base, lesson) {
  if (!process.env.GRAPHDEN_REQUIRE_TOUR_BRANCH) {
    await page.goto(base + '/?tutorial=' + lesson);
    return;
  }
  // A direct tutorial link stays on the current branch. In the hosted
  // editor the catalogue creates an owned workspace for the new handlers.
  await page.goto(base + '/?branch=main');
  await openTutorialCatalog(page);
  await page.locator('[data-lesson-id="' + lesson + '"] .gd-tour-btn-primary').click();
  await page.waitForFunction(id => typeof _tourState !== 'undefined'
    && _tourState?.lessonId === id && _tourState.sandboxBranchId
    && _tourState.sandboxBranch !== 'main' && _tourState.sandboxBranch === getCurrentBranchName(),
  lesson, {timeout: 150000});
}

async function walkLesson35(page, base, finishAndDelete) {
  await startHttpLesson(page, base, '35');
  await waitTourTitle(page, 'One request, one execution', 150000);
  assert(await clickTourButton(page, 'Next'), 'lesson 35 introduction');
  const url = await createPublication(page, 'tutorial-http-answer', 'hello HTTP');
  await waitTourTitle(page, 'Make a real HTTP request');
  const external = await openPublicResponse(page, url, 'hello HTTP', true);
  try {
    assert(await clickTourButton(page, 'Next'), 'lesson 35 response read');
    await waitTourTitle(page, 'Open tutorial-http-answer');
    await stopPublication(page, 'tutorial-http-answer', external);
    await finishAndDelete(page);
  } finally {
    await external.close();
  }
}

module.exports = {confirmStoppedPublications, startHttpLesson, trackPublications, createPublication, openPublicResponse, stopPublication, walkLesson35};
