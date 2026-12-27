#!/bin/bash
# 双击运行一次：把「Mac 端行程记录服务」「WiFi 监测」「菜单栏状态图标」交给系统 launchd 常驻，
# 以后开机自动启动，不再依赖 WorkBuddy 的后台任务。
set -u
UID_NUM="$(id -u)"
DIR="$(cd "$(dirname "$0")" && pwd)"
LOG="$DIR/lifelog/常驻安装.log"
LOGDIR="$HOME/Library/Logs/LifeLog"
mkdir -p "$DIR/lifelog" "$LOGDIR"

{
  echo "== $(date '+%F %T') 安装常驻服务"
  # 1) 结束之前临时启动的进程（避免端口冲突 / 重复监测）
  lsof -ti tcp:8787 2>/dev/null | xargs kill 2>/dev/null
  pkill -f "routerwatch.py" 2>/dev/null
  pkill -f "lifelog-menubar/LifeLogStatus.app" 2>/dev/null
  sleep 0.8

  # 2) 加载三个 LaunchAgent（行程记录服务 / WiFi 监测 / 菜单栏状态图标）
  for L in com.zhenan.lifelog-server com.zhenan.wifi-watch com.zhenan.lifelog-menubar; do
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
    echo "Mac 行程记录服务：未起来，下面是诊断信息："
    launchctl print "gui/$UID_NUM/com.zhenan.lifelog-server" 2>/dev/null | grep -E "state =|last exit code|runs ="
    echo "--- 启动日志末尾："
    tail -8 "$LOGDIR/server.log" 2>/dev/null
    tail -8 "$LOGDIR/launchd-server.err.log" 2>/dev/null
  fi
  if pgrep -f "routerwatch.py" >/dev/null 2>&1; then
    echo "WiFi 监测：正常"
  else
    echo "WiFi 监测：未起来，下面是诊断信息："
    launchctl print "gui/$UID_NUM/com.zhenan.wifi-watch" 2>/dev/null | grep -E "state =|last exit code|runs ="
    tail -8 "$LOGDIR/wifi-watch.log" 2>/dev/null
  fi
  if pgrep -f "lifelog-menubar/LifeLogStatus.app" >/dev/null 2>&1; then
    echo "菜单栏状态图标：正常"
  else
    open "$DIR/lifelog-menubar/LifeLogStatus.app" 2>/dev/null
    echo "菜单栏状态图标：已用应用方式启动"
  fi
} 2>&1 | tee "$LOG"

echo
echo "完成。以后开机自动常驻，不再占用 WorkBuddy 的后台任务。"
read -n 1 -s -r -p "按任意键关闭窗口…"
echo
