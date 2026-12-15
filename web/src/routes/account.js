/**
 * routes/account.js - Lazy route chunk for account switcher & status controls.
 */
var global = typeof window !== 'undefined' ? window : this;
if (global.__agLazy && typeof global.__agLazy.load === 'function') {
  global.__agLazy.load('patches/account_switcher.js').catch(function () {});
}
