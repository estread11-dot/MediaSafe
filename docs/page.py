"""Делает из инструкции одну страницу, которую открывает любой браузер: картинки лежат внутри неё.

Запуск: python docs/page.py docs/Инструкция.md Инструкция.html
"""
import base64, html, os, re, sys

source, target = sys.argv[1:3]
folder = os.path.dirname(os.path.abspath(source))

STYLE = """
body{margin:0;background:#dcebf5;font:17px/1.6 "Segoe UI",system-ui,sans-serif;color:#17191c}
main{max-width:820px;margin:32px auto;background:#fff;border-radius:20px;padding:36px 48px 48px}
h1{font-size:30px;line-height:1.25;margin:0 0 18px}h2{font-size:23px;margin:38px 0 10px;color:#168acd}h3{font-size:18px;margin:24px 0 6px}
p{margin:10px 0}li{margin:6px 0}img{max-width:100%;border-radius:12px;margin:12px 0;display:block}
code{background:#f1f4f6;border-radius:5px;padding:1px 6px;font:15px Consolas,monospace}a{color:#168acd}
table{border-collapse:collapse;width:100%;margin:12px 0}td,th{border-bottom:1px solid #e4e8eb;padding:9px 10px;text-align:left;vertical-align:top}th{color:#7d868f;font-weight:600}
@media(max-width:700px){main{margin:0;border-radius:0;padding:24px 20px}}
@media(prefers-color-scheme:dark){body{background:#15181a;color:#f1f3f4}main{background:#1f2224}code{background:#2b2f32}td,th{border-color:#363a3e}h2,a{color:#64bef3}}
"""


def line(text):
    def picture(match):
        path = os.path.join(folder, match[2])
        kind = 'jpeg' if path.endswith('.jpg') else 'png'
        data = base64.b64encode(open(path, 'rb').read()).decode()
        return f'<img alt="{match[1]}" src="data:image/{kind};base64,{data}">'

    text = html.escape(text, quote=False)
    text = re.sub(r'!\[([^\]]*)\]\(([^)]+)\)', picture, text)
    text = re.sub(r'\[([^\]]+)\]\(([^)]+?)(\.md)?\)', lambda match: f'<a href="{match[2]}{".html" if match[3] else ""}">{match[1]}</a>', text)
    text = re.sub(r'\*\*([^*]+)\*\*', r'<b>\1</b>', text)
    return re.sub(r'`([^`]+)`', r'<code>\1</code>', text)


body, kind = [], ''


def switch(to):
    """Закрывает прежний список или таблицу и открывает новый."""
    global kind
    if kind == to:
        return
    if kind:
        body.append(f'</{kind}>')
    if to:
        body.append(f'<{to}>')
    kind = to


title = ''
for text in open(source, encoding='utf-8').read().split('\n'):
    if match := re.match(r'(#{1,3}) (.+)', text):
        switch('')
        title = title or match[2]
        body.append(f'<h{len(match[1])}>{line(match[2])}</h{len(match[1])}>')
    elif match := re.match(r'\d+\. (.+)', text):
        switch('ol')
        body.append(f'<li>{line(match[1])}</li>')
    elif match := re.match(r'- (.+)', text):
        switch('ul')
        body.append(f'<li>{line(match[1])}</li>')
    elif text.startswith('|'):
        cells = [cell.strip() for cell in text.strip('|').split('|')]
        if all(re.fullmatch(r':?-+:?', cell) for cell in cells):
            continue
        tag = 'td' if kind == 'table' else 'th'
        switch('table')
        body.append('<tr>' + ''.join(f'<{tag}>{line(cell)}</{tag}>' for cell in cells) + '</tr>')
    elif text.strip():
        switch('')
        body.append(f'<p>{line(text)}</p>')
    else:
        switch('')
switch('')
page = f'<!doctype html><html lang="ru"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>{html.escape(title)}</title><style>{STYLE}</style></head><body><main>{"".join(body)}</main></body></html>'
open(target, 'w', encoding='utf-8', newline='\n').write(page)
print(f'{target}: {len(page) // 1024} КБ')
