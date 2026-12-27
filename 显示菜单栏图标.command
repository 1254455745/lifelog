#!/bin/bash
# 让菜单栏的波形状态图标重新显示出来（之前点过「隐藏菜单栏图标」的话用这个恢复）
cd "$(dirname "$0")" || exit 1
UID_N=$(id -u)
APP="$(cd "$(dirname "$0")" && pwd)/lifelog-menubar/LifeLogStatus.app"

echo "正在恢复菜单栏状态图标…"
if launchctl print "gui/$UID_N/com.zhenan.lifelog-menubar" >/dev/null 2>&1; then
  launchctl kickstart -k "gui/$UID_N/com.zhenan.lifelog-menubar" 2>/dev/null
else
  # 还没注册成系统常驻服务时，直接启动应用一次
  open "$APP" 2>/dev/null
fi
sleep 1.2
if pgrep -f "lifelog-menubar/LifeLogStatus.app" >/dev/null 2>&1; then
  echo "已恢复：菜单栏右上角重新出现波形小图标（若菜单栏图标太挤，在最右侧「…」里）。"
else
  echo "图标还没出现，可能在菜单栏最右侧「…」里；也可以双击一次「安装菜单栏状态.command」。"
fi
echo
echo "提示：点图标里的「隐藏菜单栏图标」只是退出图标本身，两个后台服务不受影响；"
echo "以后想再显示，双击本文件即可。"
echo
echo "按任意键关闭本窗口…"
read -n 1 -s
