#!/bin/bash
cd "$(dirname "$0")" || exit 1
UID_N=$(id -u)
echo "=============================="
echo " 行程记录 · 常驻服务状态"
echo "=============================="
echo
for svc in com.zhenan.lifelog-server com.zhenan.wifi-watch; do
  info=$(launchctl print gui/$UID_N/$svc 2>/dev/null)
  case $svc in
    *lifelog-server) name="行程记录服务（网页 / 接收端）";;
    *wifi-watch) name="WiFi 设备监测";;
  esac
  if [ -n "$info" ]; then
    st=$(echo "$info" | awk -F' = ' '/state =/{print $2; exit}')
    pid=$(echo "$info" | awk -F' = ' '/pid =/{print $2; exit}')
    echo "● $name：${st:-未知}  PID=${pid:-—}"
  else
    echo "○ $name：未加载"
  fi
done
echo
echo "--- 网页接口自检 ---"
curl -s -m 2 http://127.0.0.1:8787/api/daemon | /usr/bin/python3 -c "import sys,json; d=json.load(sys.stdin); s=d['server']; w=d['wifi']; print('行程记录服务：运行中，已运行 %d 分钟（PID %d）'%(s['uptime']//60,s['pid'])); print('WiFi 监测：'+('运行中，%d 秒前活跃'%w['age'] if w['ok'] else '未运行'))" 2>/dev/null || echo "8787 端口暂时没有响应"
echo
echo "关闭此窗口不影响后台运行。按任意键关闭…"
read -n 1 -s
