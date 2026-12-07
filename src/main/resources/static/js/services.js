import { api } from './api.js';

export function initServices(root, notify) {
  const form = root.querySelector('form');
  const title = root.querySelector('[data-form-title]');
  const paths = root.querySelector('form [data-paths]');
  const excludes = root.querySelector('form [data-excludes]');
  const cancel = root.querySelector('[data-cancel]');
  const rows = root.querySelector('tbody');
  const empty = root.querySelector('[data-empty]');
  const pathTemplate = root.querySelector('#pathTemplate');
  const excludeTemplate = root.querySelector('#excludeTemplate');
  const rowTemplate = root.querySelector('#serviceTemplate');
  let editing = null;

  function addInput(list, template, value, keepOne) {
    const row = template.content.firstElementChild.cloneNode(true);
    row.querySelector('input').value = value;
    row.querySelector('button').addEventListener('click', () => {
      row.remove();
      if (keepOne && !list.children.length) addInput(list, template, '', keepOne);
    });
    list.append(row);
  }

  function addPathInput(value = '') {
    addInput(paths, pathTemplate, value, true);
  }

  function addExcludeInput(value = '') {
    addInput(excludes, excludeTemplate, value, false);
  }

  function values(list) {
    return [...list.querySelectorAll('input')].map((input) => input.value.trim()).filter((value) => value);
  }

  function resetForm() {
    editing = null;
    form.reset();
    paths.replaceChildren();
    excludes.replaceChildren();
    addPathInput();
    title.textContent = 'Add Service';
    cancel.hidden = true;
  }

  function editService(service) {
    editing = service.name;
    form.elements.name.value = service.name;
    paths.replaceChildren();
    service.paths.forEach((path) => addPathInput(path));
    excludes.replaceChildren();
    (service.excludes || []).forEach((path) => addExcludeInput(path));
    title.textContent = `Edit ${service.name}`;
    cancel.hidden = false;
    form.elements.name.focus();
  }

  async function removeService(service) {
    if (!confirm(`Remove ${service.name}? Existing backups are kept.`)) return;
    notify.clear();
    try {
      await api.removeService(service.name);
      if (editing === service.name) resetForm();
    } catch (error) {
      notify.error(error);
      return;
    }
    await refreshThen(`Removed ${service.name}`);
  }

  async function refreshThen(message) {
    try {
      await refresh();
      notify.ok(message);
    } catch (error) {
      notify.warn(`${message}, but the list could not be refreshed: ${error.message}`);
    }
  }

  function renderRow(service) {
    const row = rowTemplate.content.firstElementChild.cloneNode(true);
    row.querySelector('[data-name]').textContent = service.name;
    row.querySelector('[data-paths]').textContent = service.paths.join('\n');
    row.querySelector('[data-excludes]').textContent = (service.excludes || []).join('\n');
    row.querySelector('[data-edit]').addEventListener('click', () => editService(service));
    row.querySelector('[data-remove]').addEventListener('click', () => removeService(service));
    return row;
  }

  function show(services) {
    rows.replaceChildren(...services.map(renderRow));
    empty.hidden = services.length > 0;
  }

  async function refresh() {
    show(await api.listServices());
  }

  form.addEventListener('submit', async (event) => {
    event.preventDefault();
    notify.clear();
    const service = {
      name: form.elements.name.value,
      paths: [...paths.querySelectorAll('input')].map((input) => input.value),
      excludes: values(excludes),
    };
    let saved;
    try {
      saved = editing ? await api.updateService(editing, service) : await api.addService(service);
      resetForm();
    } catch (error) {
      notify.error(error);
      return;
    }
    await refreshThen(`Saved ${saved.name}`);
  });

  root.querySelector('[data-add-path]').addEventListener('click', () => addPathInput());
  root.querySelector('[data-add-exclude]').addEventListener('click', () => addExcludeInput());
  cancel.addEventListener('click', resetForm);

  resetForm();
  return { show, resetForm };
}
