/** Last fragment: stylesheet, optional launcher and a DOM-ready mount. */
function cpInstallModelMenu() {
  var panelSelector = '[data-testid="model-selector-panel"]';
  var menuSelector = panelSelector + ',[role="menu"],[role="listbox"],[role="dialog"],[data-slot="drawer-content"],[data-slot="sheet-content"]';
  var ownSelector = '#agy-custom-provider,#agy-custom-provider-launcher,[data-agy-cp-injected]';
  var records = new WeakMap(), timer = null, revision = 0;
  function own(node) {
    var element = node && (node.nodeType === 1 ? node : node.parentElement);
    return !!(element && element.closest(ownSelector));
  }
  function text(node) { return (node.textContent || '').replace(/\s+/g, ' ').trim(); }
  function usageRow(menu) {
    var nodes = menu.querySelectorAll('button,a,[role="menuitem"],span');
    for (var i = 0; i < nodes.length; i++) {
      if (!own(nodes[i]) && /^View Usage$/i.test(text(nodes[i]))) return nodes[i];
    }
    return null;
  }
  function isSettingsDialog(node) {
    if (!node) return false;
    var element = node.nodeType === 1 ? node : node.parentElement;
    if (!element) return false;
    if (typeof element.closest === 'function' && element.closest('.settings-modal-container')) return true;
    var aria = typeof element.getAttribute === 'function' ? (element.getAttribute('aria-label') || '') : '';
    if (/^Settings$/i.test(aria.trim())) return true;
    if (typeof element.querySelector === 'function' && (
      element.querySelector('input[data-settings-search="true"]') ||
      element.querySelector('[data-testid="settings-main-scroller"]')
    )) return true;
    return false;
  }
  function isHiddenDescendant(node) {
    var element = node && (node.nodeType === 1 ? node : node.parentElement);
    return !!(element && typeof element.closest === 'function' && element.closest('[hidden],[aria-hidden="true"],[style*="display: none"],[style*="display:none"]'));
  }
  function isModelMenu(menu, usage) {
    if (own(menu) || isSettingsDialog(menu) || menu.closest('[hidden],[aria-hidden="true"],[data-state="closed"]')) return false;
    if (menu.matches(panelSelector)) return true;
    // Prefer the inner host panel, not its popover/dialog ancestor.
    if (menu.querySelector(panelSelector)) return false;
    if (usage) return true;
    var titled = /^Models?$/i.test(menu.getAttribute('aria-label') || '');
    menu.querySelectorAll('h1,h2,h3,[role="heading"]').forEach(function (heading) {
      if (!isHiddenDescendant(heading) && /^Models?$/i.test(text(heading))) titled = true;
    });
    var models = Array.prototype.filter.call(menu.querySelectorAll('button,[role="menuitem"],[role="option"],[data-testid="model-selector-effort-group"]'), function (row) {
      return !own(row) && !isHiddenDescendant(row) && /^(Gemini|Claude|GPT|OpenAI|Grok|DeepSeek|Llama)\b/i.test(text(row));
    });
    // Some menu portals put the Model heading outside the menu content.
    return models.length > 0 && (titled || models.filter(function (row) { return !models.some(function (other) { return other !== row && other.contains(row); }); }).length >= 2);
  }
  function openFromMenu(menu, providerId, modelId) {
    // Use the host's dismiss handler instead of removing React-owned nodes.
    var target = cpDoc.activeElement && menu.contains(cpDoc.activeElement) ? cpDoc.activeElement : menu;
    target.dispatchEvent(new cpGlobal.KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', keyCode: 27, bubbles: true, cancelable: true }));
    cpGlobal.setTimeout(function () {
      if (providerId) cpUI.openModel(providerId, modelId);
      else cpUI.open('providers');
    }, 0);
  }
  function render(menu, usage) {
    var record = records.get(menu), section = record && record.section;
    // A host clone may preserve our marker but not its click handlers. Rebuild
    // only that foreign copy and retain the live section across normal scans.
    Array.prototype.forEach.call(menu.children, function (child) {
      if (child !== section && child.getAttribute('data-agy-cp-injected') === '1') child.remove();
    });
    if (!section || section.parentElement !== menu) {
      section = cpElement('div', 'agy-cp-menu');
      section.setAttribute('data-agy-cp-injected', '1');
      section.setAttribute('role', 'group'); section.setAttribute('aria-label', 'Custom Providers');
      record = { section: section, revision: -1 }; records.set(menu, record);
      section.addEventListener('pointerdown', function (event) { event.stopPropagation(); });
      section.addEventListener('click', function (event) {
        var button = event.target.closest('button');
        if (!button || !section.contains(button)) return;
        event.preventDefault(); event.stopPropagation();
        openFromMenu(menu, button.dataset.cpMenuProvider, button.dataset.cpMenuModel);
      });
    }
    if (record.revision !== revision) {
      section.replaceChildren(cpElement('div', 'agy-cp-menu-heading', 'Custom Providers'));
      var active = cpStore.active();
      cpStore.list().forEach(function (provider) {
        provider.models.forEach(function (model) {
          var button = cpElement('button', 'agy-cp-menu-item'); button.type = 'button';
          button.dataset.cpMenuProvider = provider.id; button.dataset.cpMenuModel = model.modelId;
          button.setAttribute('aria-pressed', String(!!active && active.id === provider.id && active.model === model.modelId));
          var label = cpElement('span', 'agy-cp-menu-label');
          label.appendChild(cpElement('span', 'agy-cp-menu-name', model.displayName || model.modelId));
          label.appendChild(cpElement('small', 'agy-cp-menu-provider', provider.name));
          button.appendChild(label); button.appendChild(cpElement('span', 'agy-cp-menu-badge', 'Custom'));
          section.appendChild(button);
        });
      });
      var manage = cpElement('button', 'agy-cp-menu-item agy-cp-menu-manage', '+ Manage Custom Providers');
      manage.type = 'button'; manage.setAttribute('data-cp-menu-manage', '1'); section.appendChild(manage);
      record.revision = revision;
    }
    // Keep the footer's own wrappers intact, with the custom catalog above it.
    var before = usage;
    while (before && before.parentElement !== menu) before = before.parentElement;
    if (section.parentElement !== menu || section.nextElementSibling !== before) menu.insertBefore(section, before);
  }
  function scan() {
    timer = null;
    if (cpDoc.querySelectorAll) {
      Array.prototype.forEach.call(cpDoc.querySelectorAll('.settings-modal-container'), function (dlg) {
        Array.prototype.forEach.call(dlg.querySelectorAll('[data-agy-cp-injected="1"]'), function (el) {
          if (typeof el.remove === 'function') el.remove();
          else if (el.parentNode) el.parentNode.removeChild(el);
        });
      });
    }
    var candidates = Array.prototype.filter.call(cpDoc.querySelectorAll(menuSelector), function (menu) { return isModelMenu(menu, usageRow(menu)); });
    candidates.forEach(function (menu) {
      if (!candidates.some(function (other) { return other !== menu && menu.contains(other); })) render(menu, usageRow(menu));
    });
  }
  function schedule() { if (timer === null) timer = cpGlobal.setTimeout(scan, 200); }
  cpStore.subscribe(function () { revision++; schedule(); });
  if (cpGlobal.__AG_DOM_HUB__ && typeof cpGlobal.__AG_DOM_HUB__.subscribe === 'function') {
    cpGlobal.__AG_DOM_HUB__.subscribe(function (changes) {
      if (!changes || !changes.length) { schedule(); return; }
      if (changes.some(function (change) {
        if (own(change.target)) return false;
        return Array.prototype.some.call(change.addedNodes || [], function (node) { return !own(node); }) ||
          Array.prototype.some.call(change.removedNodes || [], function (node) {
            return !own(node) || (node.nodeType === 1 && node.getAttribute('data-agy-cp-injected') === '1');
          });
      })) schedule();
    }, { structuralOnly: true, outsideChatOnly: true });
  } else if (cpGlobal.MutationObserver) {
    var observer = new cpGlobal.MutationObserver(function (changes) {
      if (changes.some(function (change) {
        if (own(change.target)) return false;
        if (change.type !== 'childList') return false;
        return Array.prototype.some.call(change.addedNodes, function (node) { return !own(node); }) || Array.prototype.some.call(change.removedNodes, function (node) {
          return !own(node) || (node.nodeType === 1 && node.getAttribute('data-agy-cp-injected') === '1');
        });
      })) schedule();
    });
    observer.observe(cpDoc.body, { childList: true, subtree: true });
  }
  cpDoc.addEventListener('click', function (ev) {
    var t = ev && ev.target;
    if (t && t.closest && t.closest('[data-testid="model-selector-trigger"], [aria-haspopup="menu"], [aria-haspopup="listbox"]')) {
      cpGlobal.setTimeout(schedule, 80);
    }
  }, true);
  scan();
}
function cpInstall() {
  var options = cpGlobal.__AG_CUSTOM_PROVIDER_OPTIONS__ || {};
  var started = false;
  function start() {
    if (!cpDoc.body || started) return;
    started = true;
    if (!cpDoc.getElementById('agy-custom-provider-style')) {
      var stylesheet = cpDoc.createElement('link');
      stylesheet.id = 'agy-custom-provider-style'; stylesheet.rel = 'stylesheet';
      var cssUrl = options.cssUrl;
      if (!cssUrl) {
        try {
          cssUrl = cpScriptUrl && /\/generated\//.test(cpScriptUrl) ? new URL(cpScriptUrl.slice(0, cpScriptUrl.indexOf('/generated/')) + '/custom_provider.css').href : new URL('custom_provider.css', cpScriptUrl || cpDoc.baseURI).href;
        } catch (e) { cssUrl = './custom_provider.css'; }
      }
      try {
        var cpVer = cpGlobal.__AG_ASSET_VERSION__;
        if (cpVer && String(cssUrl).indexOf('?') === -1) {
          cssUrl += '?v=' + encodeURIComponent(String(cpVer));
        }
      } catch (_) {}
      stylesheet.href = cssUrl;
      (cpDoc.head || cpDoc.documentElement).appendChild(stylesheet);
    }
    if (options.launcher === true && !cpDoc.getElementById('agy-custom-provider-launcher')) {
      var launcher = cpElement('button', 'agy-cp-launcher', '✦ Custom AI');
      launcher.id = 'agy-custom-provider-launcher'; launcher.type = 'button';
      launcher.setAttribute('aria-label', 'Open custom AI provider chat'); launcher.setAttribute('aria-haspopup', 'dialog');
      launcher.setAttribute('aria-controls', 'agy-custom-provider'); launcher.setAttribute('aria-expanded', 'false');
      launcher.addEventListener('click', function () { cpUI.toggle(); });
      cpDoc.body.appendChild(launcher);
    }
    cpUI.mount();
    cpUI.updateTheme();
    cpInstallModelMenu();
    if (cpGlobal.__agLazy && typeof cpGlobal.__agLazy.markLoaded === 'function') {
      cpGlobal.__agLazy.markLoaded('patches/custom_provider.js');
    }
  }
  if (cpDoc.readyState === 'loading') cpDoc.addEventListener('DOMContentLoaded', start, { once: true });
  else start();
}
cpInstall();
