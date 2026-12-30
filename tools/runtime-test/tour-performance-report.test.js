const assert = require('node:assert/strict');
const {summarize} = require('../browser-test/tour-performance-report');
const call = (kind, token, ms, status) => ({
  method: 'GET', route: '/api/graph/entities', scope: 'search', kind, token, ms, status, ttfb: 0
});
const result = summarize([
  call('start', 'a'), call('start', 'b'), call('start', 'a'),
  call('finish', 'a', 100, 200), call('finish', 'b', 5000, 500),
  call('failed', 'a', 400), call('start', 'a'), call('finish', 'a', 15, 200),
  call('start', 'c'), {kind: 'event', ms: 56}, {kind: 'longtask', ms: 99}
]);
assert.deepEqual(result.routes['GET /api/graph/entities search'], {
  requests: 5, concurrentRepeats: 1, pending: 1, failed: 1, httpErrors: 1,
  ms: {count: 2, median: 15, p95: 100, max: 100}, ttfb: {count: 2, median: 0, p95: 0, max: 0}
});
assert.equal(result.longTasks.max, 99);
assert.equal(result.slowEvents.max, 56);
assert.equal(summarize([]).longTasks, null);

const {requestToken} = require('../browser-test/tour-performance');
const token = (doc, branch) => requestToken('test', doc, {
  method: () => 'GET', url: () => '/api/graph/entities',
  headers: () => ({'x-graphden-branch': branch}), postDataBuffer: () => null
});
assert.equal(token(1, 'main'), token(1, 'main'));
assert.notEqual(token(1, 'main'), token(1, 'review'));
assert.notEqual(token(1, 'main'), token(2, 'main'));
