// Functions passed directly to Playwright must be self-contained in the page.
function ancestryNames(rows) {
  return rows.map(row => row.querySelector('.gd-canvas-name')?.textContent.trim() || '');
}

function selectedBranchCard({id, name}) {
  return selectedFnId === id && getCurrentBranchName() === name
    && !!document.querySelector('.node-overlay[data-node-id="fn-' + id
      + '"][data-original-fn-id="' + id + '"]');
}

module.exports = {ancestryNames, selectedBranchCard};
