// Run with the directory from GRAPHDEN_TOUR_AUDIT and GRAPHDEN_TOUR_TIMINGS=1.
// Keep each page independent. Identical concurrent calls may be intentional,
// so report them separately from sequential repeats and failed requests.
const fs = require('node:fs');
const path = require('node:path');

function distribution(values) {
  if (!values.length) return null;
  const sorted = [...values].sort((a, b) => a - b);
  const at = p => sorted[Math.ceil(sorted.length * p) - 1];
  return {count: values.length, median: at(.5), p95: at(.95), max: at(1)};
}

function summarize(rows) {
  const routes = new Map(), pending = new Map();
  const ui = {event: [], longtask: []};
  for (const row of rows) {
    if (Object.hasOwn(ui, row.kind)) {
      ui[row.kind].push(row.ms);
      continue;
    }
    const key = [row.method, row.route || row.group, row.scope].filter(Boolean).join(' ');
    if (!routes.has(key)) routes.set(key, {
      requests: 0, concurrentRepeats: 0, pending: 0, failed: 0, httpErrors: 0, ms: [], ttfb: []
    });
    const data = routes.get(key);
    const count = pending.get(row.token) || 0;
    if (row.kind === 'start') {
      data.requests++;
      data.pending++;
      if (count) data.concurrentRepeats++;
      pending.set(row.token, count + 1);
    } else {
      if (count) {
        data.pending--;
        pending.set(row.token, count - 1);
      }
      if (row.kind === 'failed') data.failed++;
      else if (row.status >= 400) data.httpErrors++;
      else {
        data.ms.push(row.ms);
        if (Number.isFinite(row.ttfb)) data.ttfb.push(row.ttfb);
      }
    }
  }
  for (const data of routes.values()) {
    data.ms = distribution(data.ms);
    data.ttfb = distribution(data.ttfb);
  }
  return {longTasks: distribution(ui.longtask), slowEvents: distribution(ui.event),
    routes: Object.fromEntries(routes)};
}

if (require.main === module) {
  const dir = process.argv[2];
  for (const file of fs.readdirSync(dir).filter(name => /^timing-.*\.jsonl$/.test(name)).sort()) {
    const lines = fs.readFileSync(path.join(dir, file), 'utf8').split('\n');
    lines.pop(); // A live writer may still be appending the last line.
    const audit = path.join(dir, file.replace(/^timing-/, 'spotlight-audit-').slice(0, -1));
    const lessons = fs.existsSync(audit) ? [...new Set(JSON.parse(fs.readFileSync(audit)).map(r => r.lesson))] : [];
    console.log(JSON.stringify({file, lessons, ...summarize(lines.map(line => JSON.parse(line)))}));
  }
}
module.exports = {summarize};
