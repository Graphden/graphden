// Opt-in timing evidence. Keep URLs, request bodies and response data out of reports.
const {createHmac, randomBytes} = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');

function requestToken(key, documentId, request) {
  // A branch switch can leave the prior document's requests in flight.
  // Never identify them as duplicate work in the new editor.
  const context = [documentId, request.method(), request.url(),
    request.headers()['x-graphden-branch'] || ''];
  return createHmac('sha256', key).update(JSON.stringify(context))
    .update(request.postDataBuffer() || '').digest('hex').slice(0, 16);
}

async function observeTourPerformance(page, dir, id) {
  const key = randomBytes(32);
  const output = fs.createWriteStream(path.join(dir, 'timing-' + id + '.jsonl'), {mode: 0o600});
  const write = record => output.write(JSON.stringify(record) + '\n');
  const pending = new WeakMap();
  let documentId = 0;
  page.on('request', request => {
    const url = new URL(request.url());
    if (!/^\/(api|partials)\//.test(url.pathname)) return;
    const token = requestToken(key, documentId, request);
    const [, , group] = url.pathname.split('/');
    const route = ['/api/ui/root/plan', '/api/ui/configuration/plan', '/api/ui/server-call',
      '/api/graph/layout', '/api/graph/entities', '/api/structured-input/preview',
      '/api/structured-input/apply', '/api/orgs/quota', '/api/orgs/apps',
      '/api/orgs/services'].includes(url.pathname) ? url.pathname : null;
    const scope = url.searchParams.get('scope');
    const record = {start: Date.now(), method: request.method(), token, route,
      scope: ['tree', 'index', 'search', 'subtree', 'namespace'].includes(scope) ? scope : null,
      group: /^[a-z-]{1,32}$/.test(group) ? group : 'other'};
    pending.set(request, record);
    write({kind: 'start', ...record});
  });
  page.on('response', response => {
    const request = response.request();
    if (request.isNavigationRequest() && response.frame() === page.mainFrame()
        && response.status() === 200) documentId++;
    const record = pending.get(request);
    if (record) record.status = response.status();
  });
  const finish = (request, failed) => {
    const record = pending.get(request);
    if (!record) return;
    const timing = request.timing();
    write({kind: failed ? 'failed' : 'finish', ...record, ms: Date.now() - record.start,
      ttfb: timing.responseStart < 0 ? null : Math.round(timing.responseStart - timing.requestStart)});
  };
  page.on('requestfinished', request => finish(request, false));
  page.on('requestfailed', request => finish(request, true));
  page.once('close', () => output.end());
  await page.exposeFunction('__gdTiming', write);
  const observe = () => {
    if (window !== window.top || window.__gdObserving) return;
    window.__gdObserving = true;
    for (const type of ['longtask', 'event']) {
      if (!PerformanceObserver.supportedEntryTypes.includes(type)) continue;
      new PerformanceObserver(list => {
        for (const entry of list.getEntries()) {
          window.__gdTiming({kind: type, start: Math.round(performance.timeOrigin + entry.startTime),
            ms: Math.round(entry.duration), event: entry.name});
        }
      }).observe({type, buffered: true, durationThreshold: 40});
    }
  };
  await page.addInitScript(observe);
  await page.evaluate(observe);
}
module.exports = {observeTourPerformance, requestToken};
