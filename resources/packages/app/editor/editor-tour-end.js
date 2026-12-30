// editor-tour-end.js — the END of a lesson: cleanup offer, "next up", the card.
//
// `_tourEnd` stops the poll, reads
// what the lesson created ONCE and asks one question per run shape: a
// branch-isolated lesson offers to delete its branch (full rollback — created
// namespaces first, while the branch still resolves), an in-place lesson
// lists the survivors and offers soft-deletes, a lesson that created nothing
// shows a small finished card instead of vanishing. `_tourDialog` is the shared
// centered card (title / body / primary / quiet / optional "Next up" from
// `_tourNextSection`, which the catalogue resolves — teaching order, the
// reader's ✓s, what this session can run). Continuing into the next lesson
// runs that dialog's own cleanup FIRST; from a branch-isolated run the lesson
// id is parked in localStorage (`_tourQueueNext`) because the rollback ends in
// a page-loading branch switch. Unit-tested in tools/runtime-test/tour-end.test.js.

// The lesson is over and one question is always open: what next? The answer
// lives in the CATALOGUE (teaching order, the reader's ✓s, what this session
// can run), so the picker resolves it — `{next, unfinished}` — and this builds
// the buttons. `start(id)` is the caller's: each end-of-tour dialog has its own
// cleanup to finish first, and leaving a tutorial branch alive underneath the
// next lesson would nest one scratch branch inside another.
function _tourNextSection(lessonId, note, start) {
  if (typeof _tourNextUp !== 'function') return null;
  const { next, unfinished } = _tourNextUp(lessonId);
  const actions = [];
  const label = (l) => (typeof _tourLessonLabel === 'function'
    ? _tourLessonLabel(l) : (l.id + ' · ' + (l.title || '')));
  if (next) {
    actions.push([
      _tourCopy('next-start', 'Start {lesson}', { lesson: label(next) }),
      'gd-tour-btn-primary gd-tour-next-btn', () => start(next.id)]);
  }
  // Only when it differs from `next` — otherwise one button would be offered
  // twice under two different names.
  if (unfinished) {
    actions.push([
      _tourCopy('next-unfinished', 'Start {lesson} — not done yet',
                { lesson: label(unfinished) }),
      'gd-tour-btn-quiet gd-tour-next-btn', () => start(unfinished.id)]);
  }
  if (!actions.length) return null;
  return { label: _tourCopy('next-label', 'Next up'), note, actions };
}

async function _tourEnd(nextLessonId = null) {
  // STOP THE POLL FIRST, before any await. The last `_tourAdvance` moves the
  // step index past the end, so the very next tick sees no step and tears the
  // tour down — including `_tourState`. That fired while this function was
  // awaiting the survivors fetch, and the outcome was the worst kind: the
  // dialog rendered anyway, one tick later, over a null state, so "Delete
  // them" deleted NOTHING and still reported "Tutorial items deleted".
  // (Reproduced on the stack: 600ms poll vs a ~1.5s survivors read.)
  if (_tourTimer) { clearInterval(_tourTimer); _tourTimer = null; }
  _tourStopFollowing();
  // Namespace versions must be cleaned in the owned sandbox, even when a
  // lesson or the reader switched away from it before ending the session.
  const ownedBranch = _tourOwnedBranch(_tourState);
  const cleanupBranch = _tourCleanupBranch(_tourState);
  if (cleanupBranch !== _tourSessionBranch()) {
    return _tourRestoreSession(_tourState, true, nextLessonId);
  }
  if (_tourState) {
    _tourState.phase = 'cleanup';
    _tourState.activeBranch = _tourSessionBranch();
    if (nextLessonId) _tourState.nextLessonId = nextLessonId;
    _tourSaveState();
  }
  if (!await _tourConfirmCleanupContext(cleanupBranch)) return;
  // Read what the lesson made ONCE, here — the dialog's buttons run much
  // later, and nothing else may be holding the state by then.
  const created = (_tourState?.created) || [];
  const lessonId = _tourState?.lessonId || null;
  // Escape ends the tour from ANY step, and "what would you like next?" after
  // step 2 of 9 reads as a shrug. Only a lesson whose index ran past its last
  // step was actually finished — the same condition that marks it ✓.
  const lesson = _tourLesson();
  const finished = !!lesson && (_tourState?.step || 0) >= (lesson.steps || []).length;

  // Personal graph identities outlive a sandbox branch. Review their scoped
  // undo while that branch still exists, before offering branch rollback.
  if (typeof gdTourReviewEditorConfigurationCleanup === 'function'
    && await gdTourReviewEditorConfigurationCleanup(nextLessonId)) return;

  // Branch-isolated run (org mode): the WHOLE lesson lives on a tour
  // branch, so the cleanup offer is one decision — delete the branch
  // (full rollback, returns to main) or keep it.
  // Offer the branch rollback whenever the tour OWNS a scratch branch —
  // not only while standing on it. A lesson that ended after switching
  // away (or a mis-scoped lesson) used to skip this offer entirely and
  // leak one tutorial-* branch per run.
  if (ownedBranch) {
    const branch = ownedBranch;
    const branchSample = lesson?.['template-id'] && typeof _tourStructuredChild === 'function'
      ? _tourStructuredChild(_tourState, lesson?.['template-id']) : null;
    // `thenStart` — a lesson id to open once the rollback lands. It cannot be
    // started here: the rollback ends in a branch switch, and a branch switch
    // is a page load. Park it and let `maybeStartTutorial` pick it up on the
    // other side.
    const rollback = async (thenStart) => {
      if (!await _tourConfirmCleanupContext(cleanupBranch)) return;
      return withDeletedBranchRecoverySuspended(async () => {
        let ok = true;
        let resumePlans;
        try {
          const appFailures = created.some(row => row.type === 'app-route')
            ? await _tourDeleteAppRoutes(created) : [];
          _tourSaveState();
          if (appFailures.length) {
            _tourReport(false, 'Kept lesson graph: its app route could not be removed. Return through Lessons to retry cleanup.');
            return;
          }
          const serviceFailures = typeof _tourCleanupServices === 'function' ? await _tourCleanupServices(created) : [];
          if (serviceFailures.length) {
            _tourSaveState();
            _tourReport(false, 'Kept lesson graph: worker stop or publish outcome could not be confirmed. '
              + 'Check the exact service and run, then retry cleanup.');
            return;
          }
          const pinFailures = await _tourUnpinPackages(created);
          _tourSaveState();
          if (pinFailures.length) {
            _tourReport(false, 'Kept package pins: their creation or removal could not be confirmed. '
              + 'Return through Lessons to retry cleanup.');
            return;
          }
          const children = created.filter(row => !(_tourState.sandboxBranchId && row.type === 'branch'
            && row.id === _tourState.sandboxBranchId));
          const failedBranches = await _tourDeleteCreatedBranches(children);
          if (failedBranches.length) ok = false;
          if (ok) resumePlans = window.gdSuspendUIPlans?.();
          if (ok) ok = _tourState?.sandboxBranchId
            ? await _tourDeleteOwnedBranch({type: 'branch', name: branch, id: _tourState.sandboxBranchId,
              'base-branch-id': _tourState.sandboxBaseBranchId})
            : await _tourDeleteBranch(branch);
          if (ok) {
            resumePlans = null;
            // Namespace identities and published artifacts outlive branch rows.
            // The deleted sandbox cannot route requests; finish via main while
            // retaining exact receipts and the original principal.
            _tourState.sandboxBranch = null;
            _tourState.sandboxBranchId = null;
            _tourState.sandboxBaseBranchId = null;
            _tourState.cleanupBranch = 'main';
            _tourState.activeBranch = 'main';
            _tourSaveState();
            // Deleting the scratch branch purges its versionless sample ID.
            const remaining = created.filter(row => row !== branchSample
              && !['branch', 'package-install'].includes(row.type));
            if (remaining.length || !branchSample) {
              const options = {headers: {'X-Graphden-Branch': 'main'}};
              const result = await _tourDeleteCreated(remaining, options);
              if (result.failed.length) {
                _tourReport(false, 'Kept tutorial items: exact cleanup could not finish. Return through Lessons to retry.');
                if (typeof switchToBranch === 'function') switchToBranch(null, {clearSelection: true});
                return;
              }
            }
          }
        } catch (_) { ok = false; }
        if (!ok) {
          resumePlans?.();
          _tourReport(false, _tourCopy('branch-failed',
            'Branch “{branch}” could not be deleted', { branch }));
          return;
        }
        _tourTeardown();
        // A rollback leaves the lesson's selection behind, including qualified
        // fn names and surface links. Main opens with a fresh selection.
        history.replaceState(null, '', location.pathname + location.search);
        if (thenStart) _tourQueueNext(thenStart);
        if (typeof switchToBranch === 'function') switchToBranch(null);
        _tourReport(ok, ok ? _tourCopy('branch-done', 'Tutorial branch deleted')
                           : _tourCopy('branch-failed',
                                       'Branch “{branch}” could not be deleted', { branch }));
      });
    };
    _tourDialog({
      title: _tourCopy('branch-title', 'Delete the tutorial branch?'),
      body: _tourCopy('branch-body',
                      'This lesson ran on its own branch “{branch}”. Cleanup removes'
                      + ' the resources recorded for this lesson before deleting'
                      + ' its sandbox branch and returning you to main. Keeping'
                      + ' the branch lets you continue exploring.', { branch }),
      primary: [_tourCopy('branch-confirm', 'Delete branch & return'),
                () => rollback(nextLessonId)],
      quiet: [_tourCopy('branch-keep', 'Keep branch'),
              () => _tourKeepAndContinue(nextLessonId, branch)],
      next: !nextLessonId && finished && _tourNextSection(
        lessonId,
        _tourCopy('next-note-branch',
                  'Deletes this branch first, then opens the next lesson.'),
        (id) => rollback(id)),
    });
    return;
  }

  // Which of the lesson's creations are still around? Asking the registry
  // makes this async, so the dialog is rendered from the resolved list —
  // a type the deleter knows and this list does not is a row the reader is
  // never told about (that is how a published version went unmentioned).
  const survivors = await _tourSurvivors(created);

  // Nothing to clean up. The tour used to simply vanish here, which answers
  // the cleanup question and none of the others: half the lessons create
  // nothing, and a reader working through a thirty-nine-lesson course was
  // handed an empty screen and told to go find the catalogue again. With no
  // next lesson to offer (the last one, or everything ahead locked) it still
  // vanishes — a card whose only button is Close is furniture.
  if (!survivors.length) {
    if (nextLessonId) {
      _tourTeardown();
      startTutorialIsolated(nextLessonId);
      return;
    }
    const next = finished && _tourNextSection(
      lessonId, null, (id) => { _tourTeardown(); startTutorialIsolated(id); });
    if (!next) { _tourTeardown(); return; }
    _tourDialog({
      title: _tourCopy('finished-title', 'Lesson {lesson} finished',
                       { lesson: lessonId || '' }),
      body: _tourCopy('finished-body',
                      'Nothing to clean up — this lesson only looked around.'),
      quiet: [_tourCopy('finished-close', 'Close'), () => _tourTeardown()],
      next,
    });
    return;
  }

  const listOf = (rows) => rows.map(c => c.type + ' “' + c.name
    + (c.version ? '@' + c.version : '') + '”'
    + (c.receipt === 'pending' ? ' (creation response unavailable; retained for review)' : '')).join(', ');
  const cleanup = async () => {
    if (!await _tourConfirmCleanupContext(cleanupBranch)) return false;
    const { failed } = await _tourDeleteCreated(created);
    if (failed.length) {
      _tourReport(false, _tourCopy('cleanup-failed',
                                 'Kept: {items} — the server refused',
                                 { items: listOf(failed) }));
      return false;
    }
    _tourTeardown();
    _tourReport(true, _tourCopy('cleanup-done', 'Tutorial items deleted'));
    if (nextLessonId) startTutorialIsolated(nextLessonId);
    return true;
  };
  _tourDialog({
    title: _tourCopy('cleanup-title', 'Clean up tutorial items?'),
    body: _tourCopy('cleanup-body',
                    'The tour created: {items}. Delete them, or keep them to'
                    + ' explore? (Deletes are soft.)',
                    { items: listOf(survivors) }),
    primary: [_tourCopy('cleanup-confirm', 'Delete them'), cleanup],
    quiet: [_tourCopy('cleanup-keep', 'Keep & close'),
            () => _tourKeepAndContinue(nextLessonId)],
    next: !nextLessonId && finished && _tourNextSection(
      lessonId,
      _tourCopy('next-note-items',
                'Deletes the items above first, then opens the next lesson.'),
      async (id) => { if (await cleanup()) startTutorialIsolated(id); }),
  });
}

// The popover doubles as a small centered dialog: title, body, up to one
// primary and one quiet action, and an optional "next up" section under them.
// Three end-of-tour prompts built the same DOM by hand before this.
function _tourDialog({ title, body, primary, quiet, next }) {
  const { pop } = _tourEnsureEls();
  _tourSpotHide();
  let view;
  try {
    view = window.gdTourSessionGraph.view({surface: 'end', lesson: '', index: 0,
      total: 0, title, body, manual: true, 'next-label': next?.label || '',
      'next-note': next?.note || ''});
  } catch (_) {
    window.gdUIComponentFailed?.('tutorial-catalog');
    _tourTeardown(true); // Preserve the cleanup ledger for a later retry.
    if (typeof gdToast === 'function') gdToast('Tutorial presentation unavailable', 'error');
    return;
  }
  pop.replaceChildren();
  pop.onkeydown = null;   // the catalogue's Escape→Cancel, if it was open
  pop.classList.add('gd-tour-visible');
  _tourCenterPop(pop);
  // Same rule as a step: on a phone this is a bottom sheet, not a 360px box
  // floating in a 390px window.
  pop.classList.toggle('gd-tour-sheet', _tourNarrow());
  const titleEl = view.title;
  const bodyEl = view.body;
  const bodyCopy = bodyEl.textContent;
  bodyEl.replaceChildren();
  _tourRenderBody(bodyEl, bodyCopy);
  const foot = view.foot;
  // `primary` is optional: a card whose real action is "read the next lesson"
  // has no decision to make here, and dressing its Close up as the answer
  // would say otherwise.
  // Every exit shares the same receipts. A second choice while deletion is
  // pending could discard the ledger or submit the same deletes twice.
  const choices = [];
  function choice(label, cls, action) {
    const button = _tourBtn(label, cls, async () => {
      if (button.disabled) return;
      for (const item of choices) item.disabled = true;
      foot.setAttribute('aria-busy', 'true');
      try {
        await action();
      } finally {
        foot.removeAttribute('aria-busy');
        for (const item of choices) item.disabled = false;
      }
    });
    choices.push(button);
    return button;
  }
  if (primary) foot.appendChild(choice(primary[0], 'gd-tour-btn-primary', primary[1]));
  if (quiet) foot.appendChild(choice(quiet[0], 'gd-tour-btn-quiet', quiet[1]));
  pop.appendChild(titleEl);
  pop.appendChild(bodyEl);
  pop.appendChild(foot);
  // "What now?" is a real question at the end of a lesson, and the only answer
  // the editor used to give was "go find the catalogue again". The section
  // stays BELOW the cleanup decision — that decision is what the dialog is
  // about — but it is where the reader is already looking when they finish.
  if (next && (next.actions || []).length) {
    const box = view.next;
    const note = box.querySelector('.gd-tour-next-note');
    for (const [text, cls, onClick] of next.actions) {
      box.insertBefore(choice(text, cls, onClick), note);
    }
    pop.appendChild(box);
  }
  view.accept();
  // Same reason the steps announce themselves (ACCESSIBILITY.md — the tour is
  // deliberately not focus-trapped, so a rebuilt popup is otherwise silent):
  // the lesson just ended and this card is the only thing that says so. The
  // ids are re-set above because the step's title/body elements they used to
  // point at were thrown away by `replaceChildren`.
  pop.setAttribute('aria-labelledby', 'gd-tour-title');
  pop.setAttribute('aria-describedby', 'gd-tour-body');
  if (typeof window.gdAnnounce === 'function') {
    window.gdAnnounce(title + '. ' + (bodyEl.textContent || '').trim());
  }
}

// Say what actually happened. Every delete here is best-effort, so an
// unconditional success toast over swallowed failures is a lie the reader
// only discovers later, by finding the rows still in their graph.
function _tourReport(ok, message) {
  if (typeof gdToast === 'function') gdToast(message, ok ? undefined : 'error');
}

// A state change nothing visibly moves for (a ✓ taken off a row further down
// the list, a cleared history) still has to reach a screen reader —
// ACCESSIBILITY.md's rule, and the catalogue's controls are exactly that kind.
function _tourSay(message) {
  if (typeof window.gdAnnounce === 'function') window.gdAnnounce(message);
}
