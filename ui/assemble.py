"""把 ui/ 下的分模块源码拼成单文件 ui.html，写入 Mac 服务与手机端资源。

用法：python3 ui/assemble.py（在 ~/Documents/行程记录服务 下）
改完 ui/*.js|*.css|page.html 后运行一次即可，不需要重启常驻服务（页面刷新即生效）。
"""
import re
import subprocess
from pathlib import Path

d = Path(__file__).resolve().parent
root = d.parent


def part(name):
    return (d / name).read_text(encoding='utf-8').strip('\n')


css = '\n'.join(part(n + '.css') for n in ('main', 'studio', 'pages', 'report', 'adaptive'))
js = '\n\n'.join(part(n + '.js') for n in (
    'icons', 'head', 'shell', 'home', 'map', 'library', 'summary', 'report', 'audio', 'timeline', 'studio', 'bindings', 'init'))
out = part('page.html').replace('[[CSS]]', css).replace('[[JS]]', js).replace('[[WATCH]]', part('watch.svg')) + '\n'
out = out.replace(' onclick="event.preventDefault();document.getElementById(\'main\').focus()"', '')
unfilled = re.findall(r'\[\[\w+\]\]', out)
assert not unfilled, unfilled
subprocess.run(['node', '--check', '-'], input=out.split('<script>')[-1].split('</script>')[0], text=True, check=True)
for rel in ('lifelog/ui.html', 'lifelog-phone/assets/ui.html'):
    target = root / rel
    if target.parent.is_dir():
        target.write_text(out, encoding='utf-8')
        print('写入', target, len(out.splitlines()), '行', len(out.encode()), '字节')
    else:
        print('跳过（目录不存在）', target)
