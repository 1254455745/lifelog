#!/bin/bash
# 双击运行一次：把「Mac 端行程记录服务」和「WiFi 监测」交给系统 launchd 常驻，
# 以后开机自动启动，不再依赖 WorkBuddy 的后台任务。
set -u
UID_NUM="$(id -u)"
DIR="$(cd "$(dirname "$0")" && pwd)"
mkdir -p "$DIR/lifelog"
LOG="$DIR/lifelog/常驻安装.log"

{
  echo "== $(date '+%F %T') 安装常驻服务"
  # 1) 结束之前由 WorkBuddy 后台任务临时启动的进程（避免端口冲突 / 重复监测）
  lsof -ti tcp:8787 2>/dev/null | xargs kill 2>/dev/null
  pkill -f "wifi-watch/routerwatch.py" 2>/dev/null
  pkill -f "routerwatch.py" 2>/dev/null
  sleep 0.8

  # 2) 加载两个 LaunchAgent
  for L in com.zhenan.lifelog-server com.zhenan.wifi-watch; do
    launchctl bootout "gui/$UID_NUM/$L" 2>/dev/null
    launchctl enable "gui/$UID_NUM/$L" 2>/dev/null
    launchctl bootstrap "gui/$UID_NUM" "$HOME/Library/LaunchAgents/$L.plist" 2>&1
    echo "bootstrap $L -> exit $?"
  done
  sleep 2

  # 3) 自检
  if curl -s -m 3 http://127.0.0.1:8787/api/phone/version >/dev/null 2>&1; then
    echo "Mac 行程记录服务：正常（8787 端口）"
  else
    echo "Mac 行程记录服务：未起来，下面是最近的错误日志："
    tail -5 "$DIR/lifelog/launchd.err.log" 2>/dev/null
    tail -5 "$DIR/lifelog/launchd.out.log" 2>/dev/null
  fi
  if pgrep -f "routerwatch.py" >/dev/null 2>&1; then
    echo "WiFi 监测：正常"
  else
    echo "WiFi 监测：未起来，查看 $DIR/wifi-watch/launchd.err.log"
  fi
} 2>&1 | tee "$LOG"

echo
echo "完成。以后开机自动常驻，不再占用 WorkBuddy 的后台任务。"
read -n 1 -s -r -p "按任意键关闭窗口…"
echo
