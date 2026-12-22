#!/bin/bash
# adb 稳定连接封装：Windows 上 adb 每次独立调用可能重启 daemon 导致设备掉线，
# 这个脚本把「起 daemon → 等设备 → 执行命令」放进同一个进程里做。
#
# 用法：./test/adb-run.sh "shell input tap 100 200"
#       ./test/adb-run.sh --no-setup install -r app.apk
ADB="/c/Users/yuesf1/AppData/Local/Android/Sdk/platform-tools/adb.exe"
HOST="192.168.137.153"
# Git Bash 会把 /sdcard/... 误转成 Windows 路径，交给 adb shell 时保持原样
export MSYS_NO_PATHCONV=1

setup() {
  "$ADB" kill-server >/dev/null 2>&1
  sleep 2
  "$ADB" start-server >/dev/null 2>&1
  sleep 6
  # mdns 拿连接端口直接连，比等 daemon 自动发现稳
  local port
  # 同一个局域网可能有别的设备，必须只挑目标主机上的 adb-tls-connect
  port=$("$ADB" mdns services 2>/dev/null \
    | grep "adb-tls-connect" \
    | grep "$HOST" \
    | head -1 \
    | sed 's/.*://')
  if [ -n "$port" ]; then
    "$ADB" connect "$HOST:$port" >/dev/null 2>&1
  fi
  # 最多等 40 秒
  for i in $(seq 1 20); do
    sleep 2
    # 串行号里可能带空格和括号，不能用 awk $1；按 tab 切第一段
    SERIAL=$("$ADB" devices 2>/dev/null | tr -d '\r' | grep $'\tdevice' | head -1 | cut -f1)
    if [ -n "$SERIAL" ]; then
      export SERIAL
      echo "[adb] 已连接 $SERIAL" >&2
      return 0
    fi
  done
  echo "[adb] 设备没连上" >&2
  return 1
}

if [ "$1" = "--no-setup" ]; then
  shift
  "$ADB" "$@"
  exit $?
fi

if ! setup; then exit 1; fi

# 一次连接里跑多条命令，避免无线调试频繁掉线
if [ "$1" = "--batch" ]; then
  shift
  export ADB SERIAL
  sh -c "$1"
  exit $?
fi

# 明确指定设备，避免 "more than one device/emulator"
"$ADB" -s "$SERIAL" "$@"
