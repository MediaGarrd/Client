import assert from 'node:assert/strict';
import { test } from 'node:test';
import { rowDownload, rowTask } from '../../main/resources/static/js/backup-model.js';

const view = (id, rowTasks = new Map(), latestTask = null, available = true) =>
  rowDownload({ id, rowTasks, latestTask, available });

test('an idle row shows the download button', () => {
  assert.deepEqual(view('a'), { downloading: false, disabled: false, percent: 0 });
});

test('the latest task shows progress on its matching row only', () => {
  const latest = { taskId: 't', backupId: 'a', bytesWritten: 50, totalBytes: 200 };
  assert.deepEqual(view('a', new Map(), latest), { downloading: true, disabled: true, percent: 25 });
  assert.equal(view('b', new Map(), latest).downloading, false);
});

test('a pending latest task uses its optimistic id', () => {
  const pending = { taskId: null, backupId: 'a', bytesWritten: 0, totalBytes: 0 };
  assert.deepEqual(view('a', new Map(), pending), { downloading: true, disabled: true, percent: 0 });
});

test('a server-corrected id moves the spinner', () => {
  const latest = { taskId: null, backupId: 'a', bytesWritten: 0, totalBytes: 0 };
  latest.backupId = 'b';
  assert.equal(view('a', new Map(), latest).downloading, false);
  assert.equal(view('b', new Map(), latest).downloading, true);
});

test('a row keeps its own task over the latest task', () => {
  const own = { taskId: 'own', bytesWritten: 10, totalBytes: 100 };
  const latest = { taskId: 'own', backupId: 'a', bytesWritten: 90, totalBytes: 100 };
  assert.equal(rowTask('a', new Map([['a', own]]), latest), own);
  assert.equal(view('a', new Map([['a', own]]), latest).percent, 10);
});

test('an unavailable row is disabled, and a finished task clears', () => {
  assert.equal(view('a', new Map(), null, false).disabled, true);
  const latest = { taskId: 't', backupId: 'a', bytesWritten: 1, totalBytes: 2 };
  assert.equal(view('a', new Map(), latest).downloading, true);
  assert.equal(view('a', new Map(), null).downloading, false);
});
