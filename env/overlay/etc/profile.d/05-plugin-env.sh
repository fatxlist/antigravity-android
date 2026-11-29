# 05-plugin-env.sh -- Android plugin CLI credential bridge (GH_TOKEN / GITHUB_TOKEN + git helper).
# Loaded by login shells via /etc/profile and non-interactive bash via BASH_ENV.
# Never prints or logs secrets; respects explicit GH_TOKEN / GITHUB_TOKEN overrides and AGY_ACCOUNT.

if [ -n "${PREFIX:-}" ]; then
    _agy_home="${HOME:-$(dirname "$PREFIX")}"
    _agy_secrets="${AGY_PLUGIN_SECRETS_FILE:-${XDG_CONFIG_HOME:-$_agy_home/.config}/antigravity/plugin-secrets.json}"
    if [ -r "$_agy_secrets" ] && [ -x "$PREFIX/bin/python3" ] && [ -f "$PREFIX/bin/agy-plugin-env" ]; then
        if [ -z "${GH_TOKEN:-}" ] && [ -z "${GITHUB_TOKEN:-}" ]; then
            eval "$("$PREFIX/bin/python3" -B "$PREFIX/bin/agy-plugin-env" sh 2>/dev/null)" || true
        elif [ "${_AGY_GH_TOKEN_SOURCE:-}" = "plugin" ] && [ "${AGY_ACCOUNT:-}" != "${_AGY_GH_TOKEN_ACCOUNT:-}" ]; then
            eval "$("$PREFIX/bin/python3" -B "$PREFIX/bin/agy-plugin-env" sh 2>/dev/null)" || true
        fi
    fi
    unset _agy_home _agy_secrets

    if [ -z "${GIT_CONFIG_COUNT:-}" ] && [ -x "$PREFIX/bin/agy-git-credential" ]; then
        export GIT_CONFIG_COUNT=1
        export GIT_CONFIG_KEY_0="credential.https://github.com.helper"
        export GIT_CONFIG_VALUE_0="$PREFIX/bin/agy-git-credential"
    fi

    # Lightweight inline AGY_ACCOUNT=... wrappers so per-command account selection
    # (e.g. `AGY_ACCOUNT=account-2 gh api user` or `AGY_ACCOUNT=work git push`)
    # re-resolves credentials in a subshell without mutating the outer shell's token.
    gh() {
        if [ "${AGY_ACCOUNT:-}" != "${_AGY_GH_TOKEN_ACCOUNT:-}" ] \
                && [ -x "${PREFIX:-}/bin/python3" ] && [ -f "${PREFIX:-}/bin/agy-plugin-env" ]; then
            (
                eval "$("$PREFIX/bin/python3" -B "$PREFIX/bin/agy-plugin-env" sh 2>/dev/null)" || true
                exec "$PREFIX/bin/gh" "$@"
            )
            return $?
        fi
        command gh "$@"
    }

    git() {
        if [ "${AGY_ACCOUNT:-}" != "${_AGY_GH_TOKEN_ACCOUNT:-}" ] \
                && [ -x "${PREFIX:-}/bin/python3" ] && [ -f "${PREFIX:-}/bin/agy-plugin-env" ]; then
            (
                eval "$("$PREFIX/bin/python3" -B "$PREFIX/bin/agy-plugin-env" sh 2>/dev/null)" || true
                exec "$PREFIX/bin/git" "$@"
            )
            return $?
        fi
        command git "$@"
    }
fi
