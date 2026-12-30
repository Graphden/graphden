'use strict';

// Drive the same guided lessons as the isolated integration fixture using
// the signed-in editor and the template identities from its own catalogue.
const {chromium} = require('playwright');
const {newContext, nodeApiJson} = require('./edit-test-helpers');
const {installSpotlightAudit, waitTourTitle} = require('./tutorial-tour-helpers');
const {walkLesson, lessonIds} = require('./fixtures/structured-lesson-lifecycle');

async function run() {
  const origin = new URL(process.env.GRAPHDEN_URL || 'http://localhost:9002').origin;
  const catalogue = await nodeApiJson('GET', '/api/tour');
  const templates = catalogue['structured-templates'];
  for (const id of lessonIds) {
    const {browser, page} = await newContext(chromium, {boot: false});
    try {
      page.setDefaultTimeout(150000);
      await installSpotlightAudit(page);
      await walkLesson(page, origin, templates[id], id, async title => {
        await waitTourTitle(page, title, 150000);
        console.log('Lesson', id, 'reached', title);
      });
    } finally {
      await browser.close();
    }
  }
}

run().catch(error => { console.error(error); process.exitCode = 1; });
