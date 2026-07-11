#!/usr/bin/env bash
# Publishes this app's real commit history to the public mirror repo
# (git@github.com:jacobh-gh/screenshot-tool.git), filtered so no other
# path from the private gpos-dev monorepo is ever exposed.
#
# Usage: run from anywhere; operates on the monorepo this script lives in.
#   ./publish-mirror.sh            # push filtered history to mirror main
#   ./publish-mirror.sh --dry-run  # do the filter + diff, skip the push
#
# Requires: git-filter-repo (Fedora: sudo dnf install git-filter-repo)
#
# How it works: clones the monorepo into a throwaway temp dir, runs
# `git filter-repo` to keep only apps/screenshot-toolbar/ (rerooted to
# the repo root), then force-pushes that filtered branch as `main` on
# the mirror. This is a full history replace, not a merge -- the mirror
# has no independent commits of its own (it's push-only), so this is
# safe and keeps the mirror's history a true match of the monorepo's.

set -euo pipefail

MIRROR_REMOTE="git@github.com:jacobh-gh/screenshot-tool.git"
APP_PATH="apps/screenshot-toolbar"
MONOREPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

DRY_RUN=false
if [[ "${1:-}" == "--dry-run" ]]; then
    DRY_RUN=true
fi

if ! command -v git-filter-repo >/dev/null 2>&1 && ! git filter-repo --version >/dev/null 2>&1; then
    echo "error: git-filter-repo not found. Install with: sudo dnf install git-filter-repo" >&2
    exit 1
fi

if [[ -n "$(cd "$MONOREPO_ROOT" && git status --porcelain -- "$APP_PATH")" ]]; then
    echo "error: uncommitted changes under $APP_PATH -- commit or stash first" >&2
    exit 1
fi

WORKDIR="$(mktemp -d)"
trap 'rm -rf "$WORKDIR"' EXIT

echo "==> cloning monorepo into scratch dir"
git clone --quiet --no-local "$MONOREPO_ROOT" "$WORKDIR/split"

echo "==> filtering history to $APP_PATH"
(
    cd "$WORKDIR/split"
    git filter-repo --quiet --path "$APP_PATH/" --path-rename "$APP_PATH/:"
)

GITIGNORE="$WORKDIR/split/.gitignore"
if [[ ! -f "$GITIGNORE" ]]; then
    echo "==> adding .gitignore for standalone build artifacts"
    cat > "$GITIGNORE" <<'EOF'
# Android / Gradle
build/
.gradle/
local.properties
*.apk
*.ap_
*.dex
captures/

# IDE
.idea/
*.iml
.DS_Store
EOF
    (cd "$WORKDIR/split" && git add .gitignore && git commit --quiet -m "Add .gitignore for standalone app build artifacts")
fi

if $DRY_RUN; then
    echo "==> dry run: showing what would change on mirror main"
    git clone --quiet "$MIRROR_REMOTE" "$WORKDIR/mirror-check" 2>/dev/null || mkdir -p "$WORKDIR/mirror-check"
    (cd "$WORKDIR/mirror-check" && git log --oneline -1 2>/dev/null) || echo "(mirror has no main yet)"
    echo "--- new HEAD would be ---"
    (cd "$WORKDIR/split" && git log --oneline -5)
    echo "(dry run: nothing pushed)"
    exit 0
fi

echo "==> pushing filtered history to mirror main (force)"
(cd "$WORKDIR/split" && git push --force "$MIRROR_REMOTE" HEAD:main)

echo "==> done"
