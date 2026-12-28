// Choose between a literal value and a function reference.
function openLiteralVsRefChooser({ anchorEl, ariaLabel, litLabel, refLabel,
                                   onLiteral, onRef, extraButtons }) {
  openInlineEditPopover({
    anchorEl,
    ariaLabel,
    noSave: true,
    makeControl(root) {
      const wrap = document.createElement('div');
      wrap.className = 'free-arg-bind-chooser';
      const mk = (label, handler) => {
        const btn = document.createElement('button');
        btn.type = 'button';
        btn.className = 'arg-value-edit-btn arg-value-edit-btn-secondary';
        btn.textContent = label;
        btn.addEventListener('click', (e) => {
          e.preventDefault();
          closeInlineEdit();
          handler();
        });
        wrap.appendChild(btn);
        return btn;
      };
      const litBtn = mk(litLabel, onLiteral);
      mk(refLabel, onRef);
      for (const b of extraButtons || []) mk(b.label, b.handler);
      root.insertBefore(wrap, root.firstChild);
      return litBtn;  // initial focus target
    },
    async doSave() { return false; }
  });
}
