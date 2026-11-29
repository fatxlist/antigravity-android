# Project Folder Safe Deletion (`web/src/patches/project_delete_folder`)

## Overview
Adds an opt-in, unchecked-by-default `"Also delete project folder from storage"` checkbox inside local Delete Project / Remove Workspace confirmation dialogs. Never shown for remote/cloud workspaces (`backendType === 2` / `isRemote === true`) or protected app/external roots. When confirmed while checked, calls `AndroidBridge.deleteProjectFolder(token, path)` which validates canonical paths and deletes without following symlinks (`ProjectFolderDeleter`).
