const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');

const source = fs.readFileSync(path.join(__dirname, '../../main/resources/static/js/recipient-id-type.js'), 'utf8');

function element(props) {
    const listeners = {};
    return Object.assign({
        listeners,
        addEventListener: (event, callback) => { (listeners[event] = listeners[event] || []).push(callback); },
        fire(event) { (listeners[event] || []).forEach(callback => callback()); }
    }, props);
}

function harness(country, chosen = '') {
    const form = element({});
    const field = element({hidden: true});
    const countryField = element({id: 'pay-country', value: country, form});
    const select = element({dataset: {countryField: 'pay-country'}, value: chosen, required: false,
        closest: () => field});
    const context = {
        document: {
            getElementById: id => (id === 'pay-country' ? countryField : null),
            querySelectorAll: () => [select]
        },
        setTimeout: fn => fn()
    };
    vm.runInNewContext(source, context);
    const set = value => { countryField.value = value; countryField.fire('change'); };
    return {field, select, countryField, form, set};
}

test('hidden for Spain, with no document type', () => {
    const h = harness('ES');
    assert.equal(h.field.hidden, true);
    assert.equal(h.select.value, '');
    assert.equal(h.select.required, false);
});

test('an EU country preselects the VAT number; outside the EU the choice is required', () => {
    const h = harness('ES');
    h.set('FR');
    assert.equal(h.field.hidden, false);
    assert.equal(h.select.value, '02');
    h.set('US');
    assert.equal(h.select.value, '', 'a non-EU customer must choose');
    assert.equal(h.select.required, true);
    h.set('es');
    assert.equal(h.field.hidden, true);
    assert.equal(h.select.value, '');
});

test('a document someone chose is kept when the country changes, and a reset starts again', () => {
    const h = harness('US');
    h.select.value = '03';
    h.select.fire('change');
    h.set('DE');
    assert.equal(h.select.value, '03');
    h.countryField.value = 'ES';
    h.form.fire('reset');
    assert.equal(h.field.hidden, true);
    h.set('IT');
    assert.equal(h.select.value, '02');
});

test('a choice the server sent back is kept', () => {
    const h = harness('MA', '05');
    assert.equal(h.field.hidden, false);
    assert.equal(h.select.value, '05');
});
