(() => {
  const ownerDialog = document.getElementById('admin-owner-delete-dialog');
  if (ownerDialog) {
    const form = ownerDialog.querySelector('form');
    const targetSpan = document.getElementById('admin-owner-delete-target');
    const input = document.getElementById('admin-owner-delete-confirm');
    const reason = document.getElementById('admin-owner-delete-reason');
    const submitBtn = document.getElementById('admin-owner-delete-submit');
    const cancelBtn = document.getElementById('admin-owner-delete-cancel');
    let expectedUsername = '';

    const syncSubmit = () => {
      if (!submitBtn || !input) return;
      const matches = input.value.trim() === expectedUsername && expectedUsername.length > 0;
      const hasReason = !reason || reason.value.trim().length > 0;
      submitBtn.disabled = !(matches && hasReason);
    };

    document.querySelectorAll('[data-open-owner-delete]').forEach((btn) => {
      btn.addEventListener('click', () => {
        expectedUsername = btn.getAttribute('data-owner-username') || '';
        const action = btn.getAttribute('data-delete-action') || '';
        if (form && action) form.setAttribute('action', action);
        if (targetSpan) targetSpan.textContent = expectedUsername;
        if (input) input.value = '';
        if (reason) reason.value = '';
        syncSubmit();
        ownerDialog.showModal();
        if (input) input.focus();
      });
    });

    if (input) input.addEventListener('input', syncSubmit);
    if (reason) reason.addEventListener('input', syncSubmit);
    if (cancelBtn) {
      cancelBtn.addEventListener('click', () => ownerDialog.close());
    }
  }

  const locDialog = document.getElementById('admin-location-delete-dialog');
  if (locDialog) {
    const cancelBtn = document.getElementById('admin-location-delete-cancel');
    document.querySelectorAll('[data-open-location-delete]').forEach((btn) => {
      btn.addEventListener('click', () => {
        locDialog.showModal();
        const reason = locDialog.querySelector('input[name="reason"]');
        if (reason) reason.focus();
      });
    });
    if (cancelBtn) {
      cancelBtn.addEventListener('click', () => locDialog.close());
    }
  }
})();
