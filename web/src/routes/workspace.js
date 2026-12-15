/**
 * routes/workspace.js - Lazy route chunk for workspace file/folder actions.
 */
var global = typeof window !== 'undefined' ? window : this;
if (global.__agLazy && typeof global.__agLazy.load === 'function') {
  global.__agLazy.load('patches/project_delete_folder.js').catch(function () {});
}
