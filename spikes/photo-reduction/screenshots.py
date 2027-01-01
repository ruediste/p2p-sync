"""Creates work/photos/S*.png: screenshots of generated pages with the size of a phone. Uses Playwright and Chromium.

Few real screenshots have a free license, and these can be created again without downloading them.
"""
import base64
import io
import random
import sys
from pathlib import Path

from PIL import Image
from playwright.sync_api import sync_playwright

PHOTOS = Path(__file__).resolve().parent / 'work' / 'photos'
WORDS = ('the photo is copied to the computer before it can be removed from the phone while every device of the user '
         'keeps its own list of files and compares it with the others as soon as they are connected').split()
rng = random.Random(1)


def text(count):
    return ' '.join(rng.choice(WORDS) for _ in range(count)).capitalize() + '.'


def photo(name):
    image = Image.open(PHOTOS / name).convert('RGB')
    image.thumbnail((1100, 1100))
    out = io.BytesIO()
    image.save(out, 'PNG')
    return f'<img style="width:100%;border-radius:12px" src="data:image/png;base64,{base64.b64encode(out.getvalue()).decode()}">'


def page(body, background='#fff', color='#1b1b1f'):
    return f'<body style="margin:0;padding:16px;font:16px/1.5 sans-serif;background:{background};color:{color}">{body}'


def rows(colors):
    return ''.join(f'<div style="display:flex;gap:12px;padding:10px 0;border-bottom:1px solid #8884"><div style="width:40px;height:40px;'
                   f'border-radius:20px;background:{rng.choice(colors)}"></div><div><b>{text(3)}</b><br><small>{text(8)}</small></div></div>'
                   for _ in range(14))


def pages():
    article = ''.join(f'<h2>{text(4)}</h2><p>{text(60)}</p>' for _ in range(4))
    colors = ['#d32f2f', '#1976d2', '#388e3c', '#fbc02d', '#7b1fa2', '#00838f']
    bars = ''.join(f'<rect x="{20 + i * 34}" y="{300 - h}" width="24" height="{h}" fill="{colors[i % 6]}"/>' for i, h in enumerate(rng.sample(range(40, 280), 10)))
    code = '\n'.join(' ' * (4 * (i % 4)) + f'<span style="color:#c678dd">val</span> <span style="color:#e06c75">{rng.choice(WORDS)}</span> = '
                     f'<span style="color:#98c379">"{text(3)}"</span>' for i in range(34))
    yield page(article)
    yield page(article, '#121212', '#e6e1e5')
    yield page(rows(colors))
    yield page(rows(colors), '#000', '#ddd')
    yield page(f'<h2>{text(3)}</h2><svg width="370" height="320" font-size="12">{bars}<path d="M10 300H370" stroke="#444"/></svg><p>{text(50)}</p>')
    yield page(f'<pre style="font-size:11px">{code}</pre>', '#282c34', '#abb2bf')
    for name in sys.argv[1:] or ('H003.jpg', 'H010.jpg'):
        yield page(f'<b>{text(2)}</b><p>{text(12)}</p>{photo(name)}<p>{text(40)}</p>')


with sync_playwright() as playwright:
    browser = playwright.chromium.launch(executable_path='/opt/pw-browsers/chromium' if Path('/opt/pw-browsers/chromium').exists() else None)
    # exactly 1092 x 2352 pixels. AVIF with 4:2:0 requires even sizes
    tab = browser.new_page(viewport=dict(width=416, height=896), device_scale_factor=2.625)
    for i, html in enumerate(pages()):
        tab.set_content(html)
        tab.screenshot(path=PHOTOS / f'S{i + 1:03}.png')
