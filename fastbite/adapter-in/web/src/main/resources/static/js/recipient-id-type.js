// The document type of a foreign customer on a full invoice (AEAT list L7): hidden for Spain, 02 (EU VAT
// number) preselected for EU countries, and a choice the cashier or guest must make for anyone else.
(() => {
    // Keep in step with RecipientIdType.EU_COUNTRIES (a test compares them)
    const EU = new Set(['AT', 'BE', 'BG', 'CY', 'CZ', 'DE', 'DK', 'EE', 'FI', 'FR', 'GR', 'HR', 'HU', 'IE', 'IT',
        'LT', 'LU', 'LV', 'MT', 'NL', 'PL', 'PT', 'RO', 'SE', 'SI', 'SK', 'XI']);

    function wire(select) {
        const country = document.getElementById(select.dataset.countryField);
        const field = select.closest('[data-recipient-id-type-field]');
        if (!country || !field) return;
        // True while the value is ours (preselected or empty), false once someone picked one
        let automatic = select.value === '';
        select.addEventListener('change', () => { automatic = false; });

        function sync() {
            const code = (country.value || '').trim().toUpperCase();
            const foreign = code !== '' && code !== 'ES';
            field.hidden = !foreign;
            select.required = foreign;
            if (!foreign) {
                select.value = '';
                automatic = true;
            } else if (automatic) {
                select.value = EU.has(code) ? '02' : '';
            }
        }

        country.addEventListener('input', sync);
        country.addEventListener('change', sync);
        // A form reset puts the country back to Spain without telling anyone
        if (country.form) country.form.addEventListener('reset', () => setTimeout(() => { automatic = true; sync(); }));
        sync();
    }

    document.querySelectorAll('[data-recipient-id-type]').forEach(wire);
})();
