#!/bin/bash
# 安装并启动「行程记录状态」菜单栏图标（只显示一个波形小图标，点击可看两个常驻服务状态）
cd "$(dirname "$0")" || exit 1
DIR="$(cd "$(dirname "$0")" && pwd)"
PLIST="$HOME/Library/LaunchAgents/com.zhenan.lifelog-menubar.plist"
UID_N=$(id -u)

echo "正在安装菜单栏状态图标…"
launchctl bootout "gui/$UID_N/com.zhenan.lifelog-menubar" 2>/dev/null
sleep 0.3
launchctl bootstrap "gui/$UID_N" "$PLIST" 2>&1
sleep 1
STATE=$(launchctl print "gui/$UID_N/com.zhenan.lifelog-menubar" 2>/dev/null | awk -F' = ' '/state =/{print $2; exit}')
if [ "$STATE" = "running" ] || [ -n "$(pgrep -f 'lifelog-menubar/LifeLogStatus.app' | head -1)" ]; then
  echo "已启动：菜单栏右上角出现波形小图标（或菜单栏图标被收起时，在最右侧「…」里）。"
else
  # 兜底：直接在本会话启动一次
  open "$DIR/lifelog-menubar/LifeLogStatus.app" 2>/dev/null
  echo "已用应用方式启动：菜单栏右上角出现波形小图标。若没有看到，请检查菜单栏是否隐藏了它。"
fi
echo
echo "图标含义：波形 = 服务正常；三角感叹号 = 有服务没在运行。"
echo "点一下图标可以看：行程记录服务 / WiFi 监测 是否运行、运行了多久、打开电脑网页。"
echo "点「隐藏菜单栏图标」只是隐藏，两个服务仍会继续在后台运行。"
echo
echo "按任意键关闭本窗口…"
read -n 1 -s
