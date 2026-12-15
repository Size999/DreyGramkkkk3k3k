#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
KS="$HOME/dreygram.keystore"; PW="$HOME/dreygram.senha"
read -rp "APP_ID: " APP_ID
read -rp "APP_HASH: " APP_HASH
if [ ! -f "$KS" ]; then
  head -c 32 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' > "$PW"
  keytool -genkeypair -keystore "$KS" -alias dreygram -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass "$(cat "$PW")" -keypass "$(cat "$PW")" -dname "CN=DreyGram"
fi
[ -d .git ] || git init -q -b main
git add -A
git -c user.name=DreyGram -c user.email=dreygram@users.noreply.github.com commit -qm DreyGram || true
gh auth setup-git
git remote get-url origin >/dev/null 2>&1 || gh repo create DreyGram --public --source=. --remote=origin
gh secret set APP_ID --body "$APP_ID"
gh secret set APP_HASH --body "$APP_HASH"
gh secret set KEYSTORE_PASS < "$PW"
base64 "$KS" | gh secret set KEYSTORE_B64
git push -u origin main
sleep 15
gh workflow run build.yml
echo "Build iniciado. Acompanhe com: gh run watch"
