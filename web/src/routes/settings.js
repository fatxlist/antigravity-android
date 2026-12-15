/**
 * routes/settings.js - Lazy route chunk for Settings + provider configuration.
 */
var global = typeof window !== 'undefined' ? window : this;
if (global.__agLazy && typeof global.__agLazy.load === 'function') {
  global.__agLazy.load('patches/android_settings.js').catch(function () {});
  global.__agLazy.load('patches/custom_provider.js').catch(function () {});
  global.__agLazy.load('patches/external_models.js').catch(function () {});
}
