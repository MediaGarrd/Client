import assert from 'node:assert/strict';
import { afterEach, beforeEach, mock, test } from 'node:test';
import { api } from '../../main/resources/static/js/api.js';
import { initBackups } from '../../main/resources/static/js/backups.js';

const savedDocument = globalThis.document;
const savedApi = { ...api };

function element() {
  const el = {
    disabled: false,
    title: '',
    style: { setProperty() {}, width: '' },
    classList: { toggle() {} },
    children: [],
    listeners: {},
    addEventListener(type, fn) { this.listeners[type] = fn; },
    _text: '',
    get textContent() { return this._text; },
    set textContent(value) { this._text = value; this.children = []; },
    replaceChildren(...kids) { this.children = kids; },
    querySelector() { return element(); },
    click() { return this.listeners.click(); },
  };
  return el;
}

function rowElement() {
  const parts = {};
  const row = { querySelector: (sel) => (parts[sel] ??= element()), cloneNode: () => row };
  return row;
}

function setup() {
  const template = { content: { firstElementChild: null } };
  const rowsByCall = [];
  template.content.firstElementChild = {
    cloneNode() {
      const row = rowElement();
      rowsByCall.push(row);
      return row;
    },
  };
  const tbody = element();
  const refreshButton = element();
  const selectors = { tbody, '[data-empty]': element(), '#backupTemplate': template, '[data-refresh]': refreshButton };
  const root = { querySelector: (s) => selectors[s], querySelectorAll: () => [] };
  const run = element();
  const pickup = element();
  const actions = { querySelector: (s) => (s === '[data-run]' ? run : pickup) };
  const errors = [];
  const notify = { clear() {}, error: (e) => errors.push(e) };
  const view = initBackups({ root, actions }, notify);
  const buttons = () => Object.fromEntries(tbody.children.map((r) => [r.querySelector('[data-id]').title, r.querySelector('button')]));
  return { view, pickup, errors, buttons, tbody };
}

const spinning = (button) => button.children?.length === 1 && button.children[0].className === 'row-progress-circle';
const flush = async () => { for (let i = 0; i < 10; i++) await Promise.resolve(); };
async function tick() { mock.timers.tick(2000); await flush(); }

const ARCHIVES = [
  { id: 'new', fileName: 'b.tar', sizeBytes: 2, createdAt: '2026-01-02T00:00:00Z' },
  { id: 'old', fileName: 'a.tar', sizeBytes: 1, createdAt: '2026-01-01T00:00:00Z' },
];

let ui;
beforeEach(async () => {
  mock.timers.enable({ apis: ['setTimeout'] });
  globalThis.document = { createElement: () => ({ className: '', style: { setProperty() {} } }) };
  api.listBackups = async () => ARCHIVES;
  ui = setup();
  ui.view.setAvailable(true);
  await ui.view.refresh();
});
afterEach(() => {
  mock.timers.reset();
  Object.assign(api, savedApi);
  if (savedDocument === undefined) delete globalThis.document;
  else globalThis.document = savedDocument;
});

test('Download Latest spins the newest row at once and clears it on completion', async () => {
  let release;
  api.pickupLatest = () => new Promise((r) => { release = r; });
  api.pickupProgress = async () => ({ status: 'COMPLETED', bytesWritten: 2, totalBytes: 2 });
  const click = ui.pickup.click();
  assert.equal(spinning(ui.buttons().new), true);
  assert.equal(spinning(ui.buttons().old), false);
  release({ taskId: 't1', backupId: 'new', totalBytes: 2 });
  await click;
  await tick();
  assert.equal(spinning(ui.buttons().new), false);
});

test('a server-corrected id moves the spinner to the other row', async () => {
  let release;
  api.pickupLatest = () => new Promise((r) => { release = r; });
  api.pickupProgress = async () => ({ status: 'RUNNING', bytesWritten: 1, totalBytes: 2 });
  const click = ui.pickup.click();
  assert.equal(spinning(ui.buttons().new), true);
  release({ taskId: 't1', backupId: 'old', totalBytes: 2 });
  await click;
  assert.equal(spinning(ui.buttons().new), false);
  assert.equal(spinning(ui.buttons().old), true);
});

test('a rejected pickup clears the guessed row', async () => {
  api.pickupLatest = async () => { throw new Error('nope'); };
  await ui.pickup.click();
  assert.equal(spinning(ui.buttons().new), false);
  assert.equal(ui.errors.length, 1);
});

test('a FAILED poll clears the row and notifies once', async () => {
  api.pickupLatest = async () => ({ taskId: 't1', backupId: 'new', totalBytes: 2 });
  api.pickupProgress = async () => ({ status: 'FAILED', error: 'disk full' });
  await ui.pickup.click();
  assert.equal(spinning(ui.buttons().new), true);
  await tick();
  assert.equal(spinning(ui.buttons().new), false);
  assert.deepEqual(ui.errors, ['disk full']);
});

test('the spinner survives a table re-render mid-download', async () => {
  api.pickupLatest = async () => ({ taskId: 't1', backupId: 'new', totalBytes: 2 });
  api.pickupProgress = async () => ({ status: 'RUNNING', bytesWritten: 1, totalBytes: 2 });
  await ui.pickup.click();
  ui.view.rerender();
  assert.equal(spinning(ui.buttons().new), true);
});

test('a row download and Download Latest on the same task poll it once', async () => {
  const polled = [];
  api.pickupById = async () => ({ taskId: 't1', backupId: 'new', totalBytes: 2 });
  api.pickupLatest = async () => ({ taskId: 't1', backupId: 'new', totalBytes: 2 });
  api.pickupProgress = async (taskId) => { polled.push(taskId); return { status: 'FAILED', error: 'x' }; };
  await ui.buttons().new.click();
  await ui.pickup.click();
  await tick();
  assert.deepEqual(polled, ['t1']);
  assert.deepEqual(ui.errors, ['x']);
  assert.equal(spinning(ui.buttons().new), false);
  assert.equal(ui.pickup.disabled, false);
});
