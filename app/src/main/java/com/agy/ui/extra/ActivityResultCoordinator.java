package com.agy.ui.extra;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebView;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.Locale;

import com.agy.util.BackupRestoreHelper;
import com.agy.util.DocumentsContractHelper;

/** Coordinates WebView file chooser, SAF directory picker, and backup export/import flows. */
public final class ActivityResultCoordinator {

    private static final String TAG = "ActivityResultCoord";

    public static final int REQUEST_FILE_CHOOSER = 1002;
    public static final int REQUEST_DIR_CHOOSER = 2002;
    public static final int REQUEST_BACKUP_EXPORT = 2003;
    public static final int REQUEST_BACKUP_IMPORT = 2004;

    public interface WebViewProvider {
        WebView getWebView();
    }

    private final WebViewProvider webViewProvider;
    private ValueCallback<Uri[]> filePathCallback;
    private volatile String pendingBackupScopes = "skills,conversations,configs";

    public ActivityResultCoordinator(WebViewProvider webViewProvider) {
        this.webViewProvider = webViewProvider;
    }

    /**
     * Normalizes WebView acceptTypes and expands restrictive filters so users can
     * always attach markdown, JSON, YAML, and skill/documentation files.
     */
    public static String[] expandFileChooserMimeTypes(String[] acceptTypes) {
        if (acceptTypes == null || acceptTypes.length == 0) {
            return new String[0];
        }
        LinkedHashSet<String> mimes = new LinkedHashSet<>();
        boolean hasAny = false;
        boolean hasWildcard = false;
        for (String raw : acceptTypes) {
            if (raw == null) {
                continue;
            }
            for (String part : raw.split(",")) {
                String type = part.trim();
                if (type.isEmpty()) {
                    continue;
                }
                hasAny = true;
                if ("*/*".equals(type)) {
                    hasWildcard = true;
                }
                if (type.contains("/")) {
                    mimes.add(type);
                } else if (type.startsWith(".")) {
                    String lower = type.toLowerCase(Locale.US);
                    if (".json".equals(lower)) {
                        mimes.add("application/json");
                    } else if (".md".equals(lower) || ".markdown".equals(lower)
                            || ".txt".equals(lower) || ".yaml".equals(lower)
                            || ".yml".equals(lower)) {
                        mimes.add("text/*");
                    }
                }
            }
        }
        if (!hasAny) {
            return new String[0];
        }
        if (!hasWildcard) {
            mimes.add("text/*");
            mimes.add("application/json");
            mimes.add("application/octet-stream");
        }
        return mimes.toArray(new String[0]);
    }

    public boolean onShowFileChooser(Activity activity, ValueCallback<Uri[]> callback,
                                     WebChromeClient.FileChooserParams fileChooserParams) {
        if (filePathCallback != null) {
            filePathCallback.onReceiveValue(null);
            filePathCallback = null;
        }
        this.filePathCallback = callback;

        Intent chooserIntent = null;
        String[] expandedMimes = fileChooserParams != null
                ? expandFileChooserMimeTypes(fileChooserParams.getAcceptTypes())
                : new String[0];

        if (fileChooserParams != null) {
            try {
                Intent defaultIntent = fileChooserParams.createIntent();
                if (defaultIntent != null) {
                    if (expandedMimes.length > 0) {
                        defaultIntent.setType("*/*");
                        defaultIntent.putExtra(Intent.EXTRA_MIME_TYPES, expandedMimes);
                    }
                    chooserIntent = Intent.createChooser(defaultIntent, "Select Media / Files");
                }
            } catch (Throwable t) {
                Log.w(TAG, "fileChooserParams.createIntent failed: " + t.getMessage());
            }
        }

        if (chooserIntent == null) {
            Intent contentIntent = new Intent(Intent.ACTION_GET_CONTENT);
            contentIntent.addCategory(Intent.CATEGORY_OPENABLE);
            contentIntent.setType("*/*");
            if (expandedMimes.length > 0) {
                contentIntent.putExtra(Intent.EXTRA_MIME_TYPES, expandedMimes);
            }
            if (fileChooserParams != null
                    && fileChooserParams.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                contentIntent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            }
            chooserIntent = Intent.createChooser(contentIntent, "Select Media / Files");
        }

        try {
            activity.startActivityForResult(chooserIntent, REQUEST_FILE_CHOOSER);
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "Chooser failed, fallback to plain GET_CONTENT: " + e.getMessage());
            try {
                Intent fallback = new Intent(Intent.ACTION_GET_CONTENT);
                fallback.addCategory(Intent.CATEGORY_OPENABLE);
                fallback.setType("*/*");
                if (fileChooserParams != null
                        && fileChooserParams.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                    fallback.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                }
                activity.startActivityForResult(fallback, REQUEST_FILE_CHOOSER);
                return true;
            } catch (Throwable ex) {
                Log.e(TAG, "Cannot launch file chooser: " + ex.getMessage());
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                    filePathCallback = null;
                }
                return false;
            }
        }
    }

    public void launchBackupExport(Activity activity, String scopesCsv) {
        pendingBackupScopes = (scopesCsv != null && !scopesCsv.trim().isEmpty())
                ? scopesCsv.trim() : "skills,conversations,configs";
        try {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/zip");
            intent.putExtra(Intent.EXTRA_TITLE, "antigravity-backup-"
                    + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.US)
                            .format(new Date()) + ".zip");
            activity.startActivityForResult(intent, REQUEST_BACKUP_EXPORT);
        } catch (Throwable t) {
            deliverBackupResult(activity, "{\"ok\":false,\"error\":\"cannot_open_save_dialog\"}");
        }
    }

    public void launchBackupImport(Activity activity) {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/zip");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/zip", "application/octet-stream"});
            activity.startActivityForResult(intent, REQUEST_BACKUP_IMPORT);
        } catch (Throwable t) {
            deliverBackupResult(activity, "{\"ok\":false,\"error\":\"cannot_open_file_picker\"}");
        }
    }

    public void launchDirectoryPicker(Activity activity) {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            activity.startActivityForResult(intent, REQUEST_DIR_CHOOSER);
        } catch (Throwable t) {
            Log.w(TAG, "Cannot launch directory picker: " + t.getMessage());
            WebView wv = webViewProvider != null ? webViewProvider.getWebView() : null;
            if (wv != null) {
                wv.evaluateJavascript("window.__onDirectoryPicked && window.__onDirectoryPicked(null);", null);
            }
        }
    }

    public boolean handleActivityResult(final Activity activity, int requestCode, int resultCode, Intent data) {
        if (requestCode == REQUEST_BACKUP_EXPORT) {
            if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
                final Uri destUri = data.getData();
                final String scopes = pendingBackupScopes;
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        JSONObject res = BackupRestoreHelper.exportBackup(activity, destUri, scopes);
                        deliverBackupResult(activity, res.toString());
                    }
                }, "AgyBackupExport").start();
            } else {
                deliverBackupResult(activity, "{\"ok\":false,\"cancelled\":true}");
            }
            return true;
        }
        if (requestCode == REQUEST_BACKUP_IMPORT) {
            if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
                final Uri srcUri = data.getData();
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        JSONObject res = BackupRestoreHelper.importBackup(activity, srcUri);
                        deliverBackupResult(activity, res.toString());
                    }
                }, "AgyBackupImport").start();
            } else {
                deliverBackupResult(activity, "{\"ok\":false,\"cancelled\":true}");
            }
            return true;
        }
        if (requestCode == REQUEST_DIR_CHOOSER) {
            String realPath = null;
            if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
                Uri treeUri = data.getData();
                try {
                    activity.grantUriPermission(activity.getPackageName(), treeUri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Throwable ignored) {}
                try {
                    activity.getContentResolver().takePersistableUriPermission(treeUri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Throwable ignored) {}
                realPath = DocumentsContractHelper.resolveTreeUriToPath(activity, treeUri);
            }
            final WebView wv = webViewProvider != null ? webViewProvider.getWebView() : null;
            if (wv != null) {
                final String path = realPath;
                wv.post(new Runnable() {
                    @Override
                    public void run() {
                        String jsArg = path != null ? JSONObject.quote(path) : "null";
                        wv.evaluateJavascript(
                                "window.__onDirectoryPicked && window.__onDirectoryPicked(" + jsArg + ");", null);
                    }
                });
            }
            return true;
        }
        if (requestCode == REQUEST_FILE_CHOOSER) {
            if (filePathCallback != null) {
                Uri[] results = null;
                try {
                    results = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
                } catch (Throwable t) {
                    Log.w(TAG, "parseResult error: " + t.getMessage());
                }
                if (results == null && resultCode == Activity.RESULT_OK && data != null) {
                    ClipData clipData = data.getClipData();
                    if (clipData != null && clipData.getItemCount() > 0) {
                        results = new Uri[clipData.getItemCount()];
                        for (int i = 0; i < clipData.getItemCount(); i++) {
                            results[i] = clipData.getItemAt(i).getUri();
                        }
                    } else if (data.getData() != null) {
                        results = new Uri[]{data.getData()};
                    } else if (data.getDataString() != null) {
                        results = new Uri[]{Uri.parse(data.getDataString())};
                    }
                }
                if (results != null) {
                    for (Uri uri : results) {
                        if (uri != null) {
                            try {
                                activity.grantUriPermission(activity.getPackageName(), uri,
                                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            } catch (Throwable ignored) {}
                            try {
                                activity.getContentResolver().takePersistableUriPermission(uri,
                                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            } catch (Throwable ignored) {}
                        }
                    }
                }
                filePathCallback.onReceiveValue(results);
                filePathCallback = null;
            }
            return true;
        }
        return false;
    }

    public void cancelPendingFileChooser() {
        if (filePathCallback != null) {
            try {
                filePathCallback.onReceiveValue(null);
            } catch (Throwable ignored) {
            }
            filePathCallback = null;
        }
    }

    private void deliverBackupResult(Activity activity, final String jsonResult) {
        if (activity == null) {
            return;
        }
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                WebView wv = webViewProvider != null ? webViewProvider.getWebView() : null;
                if (wv == null) {
                    return;
                }
                String js = "window.__onBackupResult&&window.__onBackupResult("
                        + JSONObject.quote(jsonResult != null ? jsonResult : "{}") + ");";
                wv.evaluateJavascript(js, null);
            }
        });
    }
}
