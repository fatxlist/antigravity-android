# GitHub Device Auth Patch (`web/src/patches/github_device_auth`)

## Overview
Integrates with `AndroidBridge`'s token-gated GitHub RFC 8628 Device Flow methods (`startGitHubDeviceAuth`, `pollGitHubDeviceAuth`, `openGitHubDevicePage`, `copyGitHubDeviceCode`, `deliverGitHubAuthCallback`) inside Settings/Plugin sign-in surfaces so mobile users can authorize GitHub accounts locally without a manual PAT paste.
