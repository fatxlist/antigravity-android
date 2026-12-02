package com.agy.util;

import android.content.res.AssetManager;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Iterator;

/** Recursively copies an asset tree onto the filesystem. */
public final class AssetUnpacker {

    private AssetUnpacker() {
    }

    public static boolean isSafeRelativeAssetPath(String rel) {
        if (rel == null || rel.isEmpty() || rel.startsWith("/") || rel.startsWith("\\") || rel.indexOf('\\') >= 0) {
            return false;
        }
        for (String seg : rel.split("/")) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                return false;
            }
        }
        return true;
    }

    public static boolean unpackByManifest(
            AssetManager assets, String assetDir, String manifestAssetPath, File destDir)
            throws IOException {
        if (assets == null || assetDir == null || manifestAssetPath == null || destDir == null) {
            return false;
        }
        String manifestText;
        try (InputStream raw = assets.open(manifestAssetPath)) {
            manifestText = IoUtil.readAll(raw, "UTF-8");
        } catch (IOException missing) {
            return false;
        }
        if (manifestText == null || manifestText.trim().isEmpty()) {
            return false;
        }
        JSONObject files;
        try {
            JSONObject root = new JSONObject(manifestText);
            files = root.optJSONObject("files");
            if (files == null) {
                files = root;
            }
        } catch (Exception badJson) {
            return false;
        }
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw new IOException("cannot create " + destDir);
        }
        String destCanonical = destDir.getCanonicalPath() + File.separator;
        int count = 0;
        boolean copiedManifest = false;
        Iterator<String> keys = files.keys();
        while (keys.hasNext()) {
            String rel = keys.next();
            if (!isSafeRelativeAssetPath(rel)) {
                throw new IOException("invalid manifest path: " + rel);
            }
            File target = new File(destDir, rel);
            if (!target.getCanonicalPath().startsWith(destCanonical)) {
                throw new IOException("invalid manifest path: " + rel);
            }
            copyFile(assets, assetDir + "/" + rel, target);
            if ("manifest.json".equals(rel)) {
                copiedManifest = true;
            }
            count++;
        }
        if (count == 0) {
            return false;
        }
        if (!copiedManifest) {
            copyFile(assets, manifestAssetPath, new File(destDir, "manifest.json"));
        }
        return true;
    }

    /**
     * Copies {@code assetDir} into {@code dest}. A leaf asset (no children) is
     * written as a file; a directory is created and recursed. Mirrors the
     * structure-driven walk used by both the runtime and env installers.
     */
    public static void copyTree(AssetManager assets, String assetDir, File dest) throws IOException {
        String[] children = assets.list(assetDir);
        if (children == null || children.length == 0) {
            copyFile(assets, assetDir, dest);
            return;
        }
        if (!dest.isDirectory() && !dest.mkdirs() && !dest.isDirectory()) {
            throw new IOException("cannot create " + dest);
        }
        for (String child : children) {
            copyTree(assets, assetDir + "/" + child, new File(dest, child));
        }
    }

    /**
     * Top-level unpack: refuses an empty/missing asset tree (fail-closed), then
     * delegates to {@link #copyTree}.
     */
    public static void unpackTree(AssetManager assets, String assetDir, File destDir)
            throws IOException {
        String[] children = assets.list(assetDir);
        if (children == null || children.length == 0) {
            throw new IOException("asset tree missing or empty: " + assetDir);
        }
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw new IOException("cannot create " + destDir);
        }
        copyTree(assets, assetDir, destDir);
    }

    public static void copyFile(AssetManager assets, String assetPath, File dest)
            throws IOException {
        File parent = dest.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("cannot create " + parent);
        }
        try (InputStream in = assets.open(assetPath);
             FileOutputStream out = new FileOutputStream(dest)) {
            IoUtil.pipe(in, out);
        }
    }
}
