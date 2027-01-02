"""準備文字辨識實驗（OcrLabTest）用的頁面和正確文字。圖片只在執行時下載，不放進專案。

用法：ocr_pages.py 工作資料夾
  pages/種類__語言__名稱[__第幾張].jpg   給 OcrLabTest 讀
  truth.json                            每一頁的正確文字（一個對話框一筆）

來源：Pepper&Carrot，David Revoy，CC BY 4.0（https://www.peppercarrot.com）。同一頁有日文、韓文、英文版，
作者連同每一頁的文字原始檔（SVG）一起公開，所以正確文字不用人工抄。

另外用同樣的台詞畫成幾條「合成的條漫」（名稱是 synth 加字體）：一般條漫的字是印刷字體，而這部漫畫的韓文版是手寫風的字。
字體要先裝好（fonts-nanum、fonts-comic-neue、fonts-dejavu-core），沒有的就略過。

種類：
  page   原本的一頁一頁（名稱是第幾話，後面是第幾頁）。相鄰的兩頁不是同一條切出來的，用來確認它們不會被接在一起
  full   一話的頁面接成一長條（模擬條漫），沒有切
  strip  同一長條每隔固定高度切一刀、各自存成 JPEG，和條漫來源的做法一樣：切的位置不看內容，會切到對話框和字
名稱後面有 w720 的是先縮到 720 像素寬再切，條漫常見的大小。
"""
import io
import json
import os
import random
import re
import sys
import time
import urllib.request
import xml.etree.ElementTree as ET

from PIL import Image, ImageDraw, ImageFont

BASE = 'https://www.peppercarrot.com/0_sources'
# 語言代碼：我們的 → 這部漫畫用的
LANGUAGES = {'ja': 'ja', 'ko': 'kr', 'en': 'en'}
EPISODES = [3, 6, 9, 13, 17, 21]
# 條漫只試韓文、英文（日文是直排的一般漫畫，不會切成條）
STRIPS = ['ko', 'en']
SVG = '{http://www.w3.org/2000/svg}'
SODIPODI = '{http://sodipodi.sourceforge.net/DTD/sodipodi-0.dtd}'


def get(url):
    for attempt in range(4):
        try:
            request = urllib.request.Request(url, headers={'User-Agent': 'ocr-lab'})
            with urllib.request.urlopen(request, timeout=60) as response:
                return response.read()
        except Exception as error:  # noqa: BLE001
            if attempt == 3: raise
            print('retry', url, error)
            time.sleep(3 * (attempt + 1))


def hidden(element, parents):
    while element is not None:
        if 'display:none' in element.get('style', '').replace(' ', ''): return True
        element = parents.get(element)
    return False


def matrix(transform):
    """SVG 的 transform → (a, b, c, d, e, f)。只認這些檔案用到的 matrix、translate、scale。"""
    m = (1.0, 0.0, 0.0, 1.0, 0.0, 0.0)
    for name, arguments in re.findall(r'(\w+)\(([^)]*)\)', transform or ''):
        v = [float(x) for x in re.split(r'[\s,]+', arguments.strip()) if x]
        if name == 'matrix': n = tuple(v)
        elif name == 'translate': n = (1, 0, 0, 1, v[0], v[1] if len(v) > 1 else 0)
        elif name == 'scale': n = (v[0], 0, 0, v[-1], 0, 0)
        else: continue
        m = (m[0] * n[0] + m[2] * n[1], m[1] * n[0] + m[3] * n[1], m[0] * n[2] + m[2] * n[3],
             m[1] * n[2] + m[3] * n[3], m[0] * n[4] + m[2] * n[5] + m[4], m[1] * n[4] + m[3] * n[5] + m[5])
    return m


def texts(svg):
    """SVG 裡畫在頁面上的每一個文字方塊：(對話和旁白, 狀聲詞)，一行一行用換行隔開。

    歪的、轉過的字（transform 有斜的分量）是畫成圖樣的狀聲詞，分開算。畫面外的是給譯者看的註記，不要。
    """
    root = ET.fromstring(svg)
    parents = {child: parent for parent in root.iter() for child in parent}
    width, height = float(root.get('width')), float(root.get('height'))
    speech, effects = [], []
    for element in root.iter():
        if element.tag == SVG + 'flowRoot':
            lines = [''.join(p.itertext()) for p in element.iter(SVG + 'flowPara')]
            anchor = element.find(f'{SVG}flowRegion/{SVG}rect')
        elif element.tag == SVG + 'text':
            spans = [s for s in element.iter(SVG + 'tspan') if s.get(SODIPODI + 'role') == 'line']
            lines = [''.join(s.itertext()) for s in spans] or [''.join(element.itertext())]
            anchor = element if element.get('x') else next(iter(spans), None)
        else:
            continue
        lines = [line.strip() for line in lines if line.strip()]
        if not lines or anchor is None or hidden(element, parents): continue
        x, y = float(anchor.get('x', 0)), float(anchor.get('y', 0))
        skewed, node = False, element
        while node is not None:
            a, b, c, d, e, f = matrix(node.get('transform'))
            skewed = skewed or abs(b) > 0.02 or abs(c) > 0.02
            x, y = a * x + c * y + e, b * x + d * y + f
            node = parents.get(node)
        if not (-0.02 * width <= x <= width and -0.02 * height <= y <= height): continue
        (effects if skewed else speech).append('\n'.join(lines))
    return speech, effects


# 合成的條漫：一般條漫用的是印刷字體，而上面那部漫畫的韓文版是手寫風的字
# (名稱, 字體檔, 要不要全部大寫)：英文漫畫的字多半全部大寫
FONTS = {
    'ko': [('Gothic', 'NanumGothicBold.ttf', False), ('Myeongjo', 'NanumMyeongjoBold.ttf', False)],
    'en': [('Comic', 'ComicNeue-Bold.otf', True), ('Sans', 'DejaVuSans-Bold.ttf', False)],
}


def font(name):
    """系統裡叫這個名字的字體檔（副檔名不管）；沒有裝就是 None。"""
    stem = os.path.splitext(name)[0]
    for folder, _, files in os.walk('/usr/share/fonts'):
        for file in files:
            if os.path.splitext(file)[0] == stem: return os.path.join(folder, file)
    return None


def synthetic(sentences, font_path, upper, seed, width=720, size=26):
    """把 [sentences]（每一句是幾行字）畫成一長條對話框。回傳圖片。"""
    rng = random.Random(seed)
    font = ImageFont.truetype(font_path, size)
    step = round(size * 1.38)
    plans, top = [], 80
    for lines in sentences:
        lines = [line.upper() if upper else line for line in lines]
        widths = [font.getbbox(line)[2] for line in lines]
        if max(widths) > width * 0.62: continue
        style = rng.choice(['bubble'] * 6 + ['box'] * 2 + ['free'])
        w, h = max(widths), step * len(lines)
        bw, bh = (round(w * 1.42 + size * 1.6), round(h * 1.42 + size * 1.2)) if style == 'bubble' else (w + size * 2, h + size * 1.2)
        left = rng.randint(16, max(17, width - int(bw) - 16))
        plans.append((style, lines, widths, left, top, int(bw), int(bh)))
        top += int(bh) + rng.randint(24, 170)
    image = Image.new('RGB', (width, top + 60))
    draw = ImageDraw.Draw(image)
    # 背景：一格一格顏色不同的「畫面」，切口上才有東西可以對
    y = 0
    while y < image.height:
        panel = rng.randint(260, 620)
        color = tuple(rng.randint(90, 215) for _ in range(3))
        draw.rectangle((0, y, width, y + panel), fill=color)
        for _ in range(6):
            shade = tuple(max(0, c - rng.randint(15, 60)) for c in color)
            cx, cy, radius = rng.randint(0, width), y + rng.randint(0, panel), rng.randint(30, 160)
            draw.ellipse((cx - radius, cy - radius, cx + radius, cy + radius), fill=shade)
        draw.rectangle((0, y + panel, width, y + panel + 14), fill='white')
        y += panel + 14
    for style, lines, widths, left, top, bw, bh in plans:
        box = (left, top, left + bw, top + bh)
        if style == 'bubble': draw.ellipse(box, fill='white', outline='black', width=3)
        elif style == 'box': draw.rectangle(box, fill=(255, 250, 225), outline='black', width=2)
        y = top + (bh - step * len(lines)) // 2
        for line, w in zip(lines, widths):
            x = left + (bw - w) // 2
            if style == 'free': draw.text((x, y), line, font=font, fill='white', stroke_width=3, stroke_fill='black')
            else: draw.text((x, y), line, font=font, fill='black')
            y += step
    return image, ['\n'.join(lines) for _, lines, *_ in plans]


def slices(strip, height, directory, name, quality=85):
    for part, top in enumerate(range(0, strip.height, height)):
        piece = strip.crop((0, top, strip.width, min(strip.height, top + height)))
        # 最後剩下一小條就不要了：真的條漫不會有只有幾十列的圖
        if piece.height < height // 4 and part > 0: break
        piece.save(os.path.join(directory, f'{name}__{part:03d}.jpg'), quality=quality)


def main(work):
    pages = os.path.join(work, 'pages')
    os.makedirs(pages, exist_ok=True)
    episodes = {int(e['name'][2:4]): e for e in json.loads(get(f'{BASE}/episodes-v1.json'))}
    truth = {}
    spoken = {language: [] for language in LANGUAGES}
    for number in EPISODES:
        episode = episodes[number]
        numbers = sorted(int(k) for k in episode['pages'] if k.isdigit())
        for language, code in LANGUAGES.items():
            if code not in episode['translated_languages']:
                print('no', language, 'for episode', number)
                continue
            images = []
            for n in numbers:
                name = f'E{number:02d}P{n:02d}'
                stem = f'page__{language}__E{number:02d}__{n:02d}'
                if not episode['pages'][str(n)].endswith('.jpg'): continue  # 動畫的那幾頁
                image = Image.open(io.BytesIO(get(f"{BASE}/{episode['name']}/low-res/{code}_{episode['pages'][str(n)]}")))
                image = image.convert('RGB')
                image.save(os.path.join(pages, stem + '.jpg'), quality=92)
                speech, effects = texts(get(f"{BASE}/{episode['name']}/lang/{code}/{name}.svg"))
                truth[stem] = {'text': speech, 'effects': effects}
                spoken[language] += [text.split('\n') for text in speech if len(text) > 3]
                images.append(image)
            if language not in STRIPS or not images: continue
            width = min(i.width for i in images)
            images = [i if i.width == width else i.resize((width, i.height * width // i.width)) for i in images]
            strip = Image.new('RGB', (width, sum(i.height for i in images)), 'white')
            top = 0
            for i in images:
                strip.paste(i, (0, top))
                top += i.height
            for suffix, wide, cut in (('', width, 1400), ('w720', 720, 1000)):
                resized = strip if wide == width else strip.resize((wide, strip.height * wide // width), Image.LANCZOS)
                name = f'{language}__E{number:02d}{suffix}'
                resized.save(os.path.join(pages, f'full__{name}.jpg'), quality=92)
                slices(resized, cut, pages, f'strip__{name}')
    for language in STRIPS:
        for n, (label, file, upper) in enumerate(FONTS[language]):
            path = font(file)
            if path is None:
                print('no font', file)
                continue
            half = len(spoken[language]) // 2
            image, drawn = synthetic(spoken[language][n * half:(n + 1) * half], path, upper, seed=n)
            name = f'{language}__synth{label}'
            image.save(os.path.join(pages, f'full__{name}.jpg'), quality=92)
            truth[f'full__{name}'] = {'text': drawn, 'effects': []}
            slices(image, 1000, pages, f'strip__{name}')
    json.dump(truth, open(os.path.join(work, 'truth.json'), 'w', encoding='utf-8'), ensure_ascii=False, indent=1)
    print(len(os.listdir(pages)), 'images,', sum(len(v['text']) for v in truth.values()), 'texts')


if __name__ == '__main__':
    main(sys.argv[1])
