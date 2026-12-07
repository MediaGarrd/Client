import { percent } from './format.js';

// The task shown on a backup row: its own download, or the Download Latest
// task when that is fetching this same backup. Derived, never copied, so one
// download is only ever tracked (and polled) once.
export function rowTask(id, rowTasks, latestTask) {
  return rowTasks.get(id) ?? (latestTask?.backupId === id ? latestTask : null);
}

export function rowDownload({ id, rowTasks, latestTask, available }) {
  const task = rowTask(id, rowTasks, latestTask);
  return {
    downloading: Boolean(task),
    disabled: Boolean(task) || !available,
    percent: task ? percent(task.bytesWritten, task.totalBytes) : 0,
  };
}
