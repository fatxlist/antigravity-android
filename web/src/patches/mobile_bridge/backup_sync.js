/**
 * patches/mobile_bridge/backup_sync.js - Backup & Restore (SAF ZIP) and
 * optional GitHub Sync rows rendered inside the Android Tools Settings card.
 */
function buildBackupSyncRows(card) {
  if (!card || !doc) return;
  if (card.querySelector('#ag-mb-backup-row')) return;

  var bridge = global.Android || global.AndroidBridge || null;
  var tok = String(global.__AG_NATIVE_BRIDGE_TOKEN__ || '');
  if (!bridge || !tok || typeof bridge.getBackupInventory !== 'function') return;

  var inv = {};
  try {
    inv = JSON.parse(String(bridge.getBackupInventory(tok) || '{}'));
  } catch (_) {}

  var row = doc.createElement('div');
  row.id = 'ag-mb-backup-row';
  row.className = 'ag-mb-row-col';

  var hdr = doc.createElement('div');
  hdr.className = 'ag-mb-row-label';
  var title = doc.createElement('div');
  title.className = 'ag-mb-row-title';
  title.textContent = 'Backup & Restore';
  var sub = doc.createElement('div');
  sub.className = 'ag-mb-row-sub';
  sub.textContent = (inv.ok
    ? ('Skills: ' + (inv.skillsCount || 0) + ' · Chats: ' + (inv.conversationsCount || 0) + ' · Project files: ' + (inv.projectsCount || 0))
    : 'Export or restore Skills, Conversations, Projects & Configs (no tokens)');
  hdr.appendChild(title);
  hdr.appendChild(sub);
  row.appendChild(hdr);

  var scopesWrap = doc.createElement('div');
  scopesWrap.className = 'ag-mb-chips';
  var scopesState = { skills: true, conversations: true, configs: true, projects: false };
  var scopeLabels = [
    ['skills', 'Skills'],
    ['conversations', 'Chats'],
    ['configs', 'Configs'],
    ['projects', 'Projects']
  ];
  scopeLabels.forEach(function (pair) {
    var key = pair[0];
    var label = pair[1];
    var cbLabel = doc.createElement('label');
    cbLabel.style.cssText = 'display:inline-flex;align-items:center;gap:4px;font-size:11px;cursor:pointer;padding:2px 6px;border-radius:6px;border:1px solid rgba(148,163,184,0.28);';
    var cb = doc.createElement('input');
    cb.type = 'checkbox';
    cb.checked = !!scopesState[key];
    cb.addEventListener('change', function () {
      scopesState[key] = cb.checked;
    });
    var span = doc.createElement('span');
    span.textContent = label;
    cbLabel.appendChild(cb);
    cbLabel.appendChild(span);
    scopesWrap.appendChild(cbLabel);
  });
  row.appendChild(scopesWrap);

  function selectedScopesCsv() {
    return Object.keys(scopesState).filter(function (k) { return scopesState[k]; }).join(',') || 'skills,conversations,configs';
  }

  var statusLine = doc.createElement('div');
  statusLine.className = 'ag-mb-row-sub';
  statusLine.style.display = 'none';

  global.__onBackupResult = function (raw) {
    try {
      var res = JSON.parse(String(raw || '{}'));
      statusLine.style.display = 'block';
      if (res.cancelled) {
        statusLine.textContent = 'Cancelled.';
      } else if (res.ok) {
        statusLine.textContent = res.restoredCount !== undefined
          ? ('Restored ' + res.restoredCount + ' files (skipped ' + (res.skippedCount || 0) + ')')
          : ('Exported ' + (res.fileCount || 0) + ' files (' + Math.round((res.bytes || 0) / 1024) + ' KB)');
        if (typeof showBridgeToast === 'function') showBridgeToast(statusLine.textContent);
      } else {
        statusLine.textContent = 'Backup error: ' + (res.error || 'unknown');
      }
    } catch (_) {}
  };

  var btnRow = doc.createElement('div');
  btnRow.className = 'ag-mb-voice-row';

  var expBtn = doc.createElement('button');
  expBtn.type = 'button';
  expBtn.className = 'ag-mb-btn';
  expBtn.textContent = 'Export ZIP';
  expBtn.addEventListener('click', function () {
    bridge.startBackupExport(tok, selectedScopesCsv());
  });

  var impBtn = doc.createElement('button');
  impBtn.type = 'button';
  impBtn.className = 'ag-mb-btn-secondary';
  impBtn.textContent = 'Restore ZIP';
  impBtn.addEventListener('click', function () {
    bridge.startBackupImport(tok);
  });

  btnRow.appendChild(expBtn);
  btnRow.appendChild(impBtn);
  row.appendChild(btnRow);
  row.appendChild(statusLine);
  card.appendChild(row);

  // GitHub Sync Row (Optional)
  if (typeof bridge.getGitHubSyncStatus === 'function') {
    var ghRow = doc.createElement('div');
    ghRow.id = 'ag-mb-ghsync-row';
    ghRow.className = 'ag-mb-row-col';

    var ghStatus = {};
    try { ghStatus = JSON.parse(String(bridge.getGitHubSyncStatus(tok) || '{}')); } catch (_) {}

    var ghHdr = doc.createElement('div');
    ghHdr.className = 'ag-mb-row-label';
    var ghTitle = doc.createElement('div');
    ghTitle.className = 'ag-mb-row-title';
    ghTitle.textContent = 'GitHub Cloud Sync (Optional)';
    var ghSub = doc.createElement('div');
    ghSub.className = 'ag-mb-row-sub';
    ghSub.textContent = ghStatus.configured
      ? ('Synced repo: ' + ghStatus.repo + ' (' + (ghStatus.branch || 'main') + ')')
      : 'Sync Skills & Conversations to a private GitHub repository';
    ghHdr.appendChild(ghTitle);
    ghHdr.appendChild(ghSub);
    ghRow.appendChild(ghHdr);

    var repoInput = doc.createElement('input');
    repoInput.type = 'text';
    repoInput.className = 'ag-mb-input';
    repoInput.placeholder = 'owner/private-backup-repo';
    repoInput.value = ghStatus.repo || '';

    var patInput = doc.createElement('input');
    patInput.type = 'password';
    patInput.className = 'ag-mb-input';
    patInput.placeholder = ghStatus.configured ? 'PAT saved (enter to replace)' : 'GitHub Personal Access Token';

    var inputsWrap = doc.createElement('div');
    inputsWrap.style.cssText = 'display:flex;flex-direction:column;gap:6px;';
    inputsWrap.appendChild(repoInput);
    inputsWrap.appendChild(patInput);
    ghRow.appendChild(inputsWrap);

    var ghBtns = doc.createElement('div');
    ghBtns.className = 'ag-mb-voice-row';

    var saveGh = doc.createElement('button');
    saveGh.type = 'button';
    saveGh.className = 'ag-mb-btn-secondary';
    saveGh.textContent = 'Save Config';
    saveGh.addEventListener('click', function () {
      var res = JSON.parse(String(bridge.configureGitHubSync(tok, repoInput.value, 'main', 'antigravity-sync.zip', patInput.value) || '{}'));
      ghSub.textContent = res.ok
        ? ('Configured: ' + res.repo + ' (' + (res.branch || 'main') + ')')
        : ('Config error: ' + (res.error || 'failed'));
      patInput.value = '';
    });

    var pushGh = doc.createElement('button');
    pushGh.type = 'button';
    pushGh.className = 'ag-mb-btn';
    pushGh.textContent = 'Push';
    pushGh.addEventListener('click', function () {
      pushGh.disabled = true;
      pushGh.textContent = 'Pushing...';
      setTimeout(function () {
        try {
          var res = JSON.parse(String(bridge.runGitHubSyncPush(tok, selectedScopesCsv()) || '{}'));
          ghSub.textContent = res.ok
            ? ('Pushed ' + (res.fileCount || 0) + ' files (' + Math.round((res.bytes || 0) / 1024) + ' KB)')
            : ('Push failed: ' + (res.error || 'error'));
        } finally {
          pushGh.disabled = false;
          pushGh.textContent = 'Push';
        }
      }, 20);
    });

    var pullGh = doc.createElement('button');
    pullGh.type = 'button';
    pullGh.className = 'ag-mb-btn-secondary';
    pullGh.textContent = 'Pull';
    pullGh.addEventListener('click', function () {
      pullGh.disabled = true;
      pullGh.textContent = 'Pulling...';
      setTimeout(function () {
        try {
          var res = JSON.parse(String(bridge.runGitHubSyncPull(tok) || '{}'));
          ghSub.textContent = res.ok
            ? ('Pulled & restored ' + (res.restoredCount || 0) + ' files')
            : ('Pull failed: ' + (res.error || 'error'));
        } finally {
          pullGh.disabled = false;
          pullGh.textContent = 'Pull';
        }
      }, 20);
    });

    ghBtns.appendChild(saveGh);
    ghBtns.appendChild(pushGh);
    ghBtns.appendChild(pullGh);
    ghRow.appendChild(ghBtns);
    card.appendChild(ghRow);
  }
}
