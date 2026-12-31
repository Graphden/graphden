// Legal local private type twins must never break the compatible picker or
// change which native type row a saved option targets (root and @ included).
const {chromium} = require('playwright');
const {assert, newContext, api, getEntities, deleteFnByName, BASE} =
  require('./edit-test-helpers');

const {openInputs, setValueConstraint} = require('./structured-input-helpers');

const suffix = '-' + process.pid + '-' + Date.now().toString(36);
const typeName = '_picker-local' + suffix;
const probeName = 'picker-owner' + suffix;
const namespaceNames = ['picker-a', 'picker-b', 'picker@1-0-0'].map(n => n + suffix);
const namespaceIds = [];

(async () => {
  const {browser, page} = await newContext(chromium, {boot: false});
  try {
    for (const name of namespaceNames) {
      await api(page, 'POST', '/api/entities/ns', new URLSearchParams({name}).toString());
    }
    const index = await api(page, 'GET', '/api/graph/entities?scope=index');
    for (const name of namespaceNames) {
      const ns = index.namespaces.find(n => n.name === name);
      assert(ns, 'native namespace exists');
      namespaceIds.push(ns.id);
    }
    const intFn = index.fns.find(f => f.name === 'int' && !f['namespace-id']);
    const constFn = index.fns.find(f => f.name === 'const');
    assert(intFn && constFn, 'primitive int and const resolved');
    for (const nsId of [null, ...namespaceIds]) {
      const body = new URLSearchParams({name: typeName, 'base-fn-id': intFn.id,
                                        constraint: JSON.stringify(['>=', 0])});
      if (nsId) body.set('namespace-id', nsId);
      await api(page, 'POST', '/api/entities/fn', body.toString());
    }
    const found = await api(page, 'GET', '/api/graph/entities?scope=search&q=' + typeName);
    const twins = found.fns.filter(f => f.name === typeName);
    assert(twins.length === 4, 'four legal private type twins exist');
    const spellings = ['', ...namespaceNames].map(n => n + '/' + typeName);
    const expectedIds = [null, ...namespaceIds].map(nsId =>
      twins.find(f => (f['namespace-id'] || null) === nsId).id);
    const compatible = await api(page, 'GET', '/partials/compatible-type-options?expected=' +
      encodeURIComponent(JSON.stringify('int')) + '&primitives=true');
    assert(compatible.status === 200 && compatible.body.includes('value="int"'),
           'compatible int request succeeds with private twins');
    for (const spelling of spellings) {
      assert(compatible.body.includes('value="' + spelling + '"'),
             'compatible options retain exact qualified owner');
    }
    await api(page, 'POST', '/api/entities/fn',
              new URLSearchParams({name: probeName, 'parent-ids': constFn.id}).toString());
    const probe = (await getEntities(page, probeName)).fns.find(f => f.name === probeName);
    assert(probe, 'native probe exists');
    page.setDefaultTimeout(120000);
    await page.goto(BASE + '/#fn:' + probe.id, {waitUntil: 'domcontentloaded'});
    await page.waitForFunction(id => window.gdStructuredInputFor?.(id)?.status === 'available'
      && selectedFnId === id, probe.id);
    await openInputs(page, probe.id);
    for (let i = 0; i < spellings.length; i++) {
      if (i) await setValueConstraint(page, probe.id, ':reset', undefined);
      await setValueConstraint(page, probe.id, spellings[i], expectedIds[i]);
    }
    console.log('PASS: canonical type picker identities and native writes');
  } catch (error) {
    process.exitCode = 1;
    console.error('FAIL:', error.message);
  } finally {
    await page.close();
    await deleteFnByName(null, probeName);
    await deleteFnByName(null, typeName);
    for (const id of namespaceIds.reverse()) await api(null, 'DELETE', '/api/entities/ns/' + id);
    await browser.close();
  }
})();
