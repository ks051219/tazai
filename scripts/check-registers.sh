#!/usr/bin/env bash
# 量测 APK 内 com.tazai.app 方法的寄存器数；任一方法 > LIMIT（默认 200）即失败。
# 用法：scripts/check-registers.sh path/to.apk [limit]
# dexdump 可用 DEXDUMP 环境变量指定；未指定时从 PATH 或 ANDROID_HOME 查找。
set -euo pipefail
APK="${1:?用法: check-registers.sh path/to.apk [limit]}"
LIMIT="${2:-200}"
DEXDUMP="${DEXDUMP:-}"
if [ -z "$DEXDUMP" ]; then
  if command -v dexdump >/dev/null 2>&1; then
    DEXDUMP="$(command -v dexdump)"
  elif [ -n "${ANDROID_HOME:-}" ]; then
    DEXDUMP="$(find "$ANDROID_HOME/build-tools" -maxdepth 2 -name dexdump -type f 2>/dev/null | sort -V | tail -1)"
  fi
fi
if [ -z "${DEXDUMP:-}" ] || [ ! -x "$DEXDUMP" ]; then
  echo "找不到 dexdump，请安装 Android build-tools 或设置 DEXDUMP=/path/to/dexdump" >&2
  exit 2
fi
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
unzip -q -o "$APK" 'classes*.dex' -d "$TMP"
# dexdump 无 -d 时仍输出每个方法的 registers 行；只统计 com/tazai 类。
for dex in "$TMP"/classes*.dex; do
  "$DEXDUMP" "$dex"
done | awk -v limit="$LIMIT" '
  /Class descriptor[[:space:]]*:/ {
    cls=$NF; gsub(/\047/, "", cls);
    in_app = (cls ~ /^Lcom\/tazai\//); name=""; type="";
  }
  in_app && /^[[:space:]]+name[[:space:]]*:/ { name=$0; sub(/^[^:]*:[[:space:]]*/, "", name) }
  in_app && /^[[:space:]]+type[[:space:]]*:/ { type=$0; sub(/^[^:]*:[[:space:]]*/, "", type) }
  in_app && /^[[:space:]]+registers[[:space:]]*:/ {
    regs=$NF + 0;
    if (regs > max) { max=regs; max_method=cls " " name type }
    if (regs > limit) { over++; printf "超限 %d > %d: %s %s%s\n", regs, limit, cls, name, type }
  }
  END {
    printf "com.tazai.app 最大寄存器数: %d (%s), 上限 %d\n", max, max_method, limit;
    if (max == 0) { print "未量到任何应用方法，APK/dex 可能不对" > "/dev/stderr"; exit 2 }
    if (over > 0) exit 1;
  }'
