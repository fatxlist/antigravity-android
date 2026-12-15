/**
 * routes/github.js - Lazy route chunk for GitHub device auth / plugins.
 */
var global = typeof window !== 'undefined' ? window : this;
if (global.__agLazy && typeof global.__agLazy.load === 'function') {
  global.__agLazy.load('patches/github_device_auth.js').catch(function () {});
}
