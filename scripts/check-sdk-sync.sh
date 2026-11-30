#!/usr/bin/env bash
# FocusPenProSDK/ が正本。app/ 側のコピーが一致しているかを検査する。
# README「SDK ファイルの正本について」の cp 手順を忘れたときに CI / ローカルで落ちる。
set -euo pipefail

cd "$(dirname "$0")/.."

# SDK 本体と AIDL は :focuspen モジュールが唯一の実体（コピー検査の対象外）。
# ここでは FocusPenProSDK/ のサンプルと app/ 側のコピーだけを突き合わせる。
pairs=(
  "FocusPenProSDK/PenSmokeTest.kt:app/src/main/java/com/example/penkeylogger/PenSmokeTest.kt"
  "FocusPenProSDK/FocusPenService.kt:app/src/main/java/com/example/penkeylogger/FocusPenService.kt"
)

failed=0
for pair in "${pairs[@]}"; do
  src="${pair%%:*}"
  dst="${pair#*:}"
  if [ ! -f "$src" ]; then
    echo "MISSING source of truth: $src" >&2
    failed=1
    continue
  fi
  if [ ! -f "$dst" ]; then
    echo "MISSING copy: $dst" >&2
    failed=1
    continue
  fi
  if ! diff -q "$src" "$dst" >/dev/null; then
    echo "DRIFT: $src != $dst" >&2
    diff -u "$src" "$dst" | head -40 >&2 || true
    failed=1
  fi
done

if [ "$failed" -ne 0 ]; then
  echo "" >&2
  echo "Sample copies are out of sync. Re-copy the files from FocusPenProSDK/ (see README)." >&2
  exit 1
fi

echo "OK: SDK sample copies are in sync"
