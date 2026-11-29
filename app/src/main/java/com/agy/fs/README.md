# Filesystem Utilities (`com.agy.fs`)

## Overview
Provides safe, validated filesystem helpers invoked from the Android bridge.

- `ProjectFolderDeleter`: Validates local workspace/project paths (`normalizeLocalPath`, allowlist inside external storage subfolders and `filesDir/projects/<name>`, strict denylist of hidden dot-dirs and app/system roots, symlink refusal) and performs non-following recursive deletion (`MAX_DELETE_DEPTH = 128`).
