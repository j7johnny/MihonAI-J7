"""準備文字辨識實驗（OcrLabTest）用的頁面和正確文字。圖片只在執行時下載，不放進專案。

用法：ocr_pages.py 工作資料夾
  pages/種類__語言__名稱[__第幾張].jpg   給 OcrLabTest 讀
  truth.json                            每一頁的正確文字（一個對話框一筆）

來源：Pepper&Carrot，David Revoy，CC BY 4.0（https://www.peppercarrot.com）。同一頁有日文、韓文、英文版，
作者連同每一頁的文字原始檔（SVG）一起公開，所以正確文字不用人工抄。

種類：
  page   原本的一頁一頁（名稱是第幾話，後面是第幾頁）。相鄰的兩頁不是同一條切出來的，用來確認它們不會被接在一起
  full   一話的頁面接成一長條（模擬條漫），沒有切
  strip  同一長條每隔固定高度切一刀、各自存成 JPEG，和條漫來源的做法一樣：切的位置不看內容，會切到對話框和字
名稱後面有 w720 的是先縮到 720 像素寬再切，條漫常見的大小。
"""
import io
import json
import os
import sys
import time
import urllib.request
import xml.etree.ElementTree as ET

from PIL import Image

BASE = 'https://www.peppercarrot.com/0_sources'
# 語言代碼：我們的 → 這部漫畫用的
LANGUAGES = {'ja': 'ja', 'ko': 'kr', 'en': 'en'}
EPISODES = [3, 6, 9, 13, 17, 21]
# 條漫只試韓文、英文（日文是直排的一般漫畫，不會切成條）
STRIPS = ['ko', 'en']
SVG = '{http://www.w3.org/2000/svg}'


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


def texts(svg):
    """SVG 裡每一個文字方塊的內容，一行一行用換行隔開。"""
    root = ET.fromstring(svg)
    parents = {child: parent for parent in root.iter() for child in parent}
    found = []
    for element in root.iter():
        if element.tag == SVG + 'flowRoot':
            lines = [''.join(p.itertext()) for p in element.iter(SVG + 'flowPara')]
        elif element.tag == SVG + 'text':
            spans = [s for s in element.iter(SVG + 'tspan') if s.get('{http://sodipodi.sourceforge.net/DTD/sodipodi-0.dtd}role') == 'line']
            lines = [''.join(s.itertext()) for s in spans] or [''.join(element.itertext())]
        else:
            continue
        lines = [line.strip() for line in lines if line.strip()]
        if lines and not hidden(element, parents): found.append('\n'.join(lines))
    return found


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
                truth[stem] = texts(get(f"{BASE}/{episode['name']}/lang/{code}/{name}.svg"))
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
    json.dump(truth, open(os.path.join(work, 'truth.json'), 'w', encoding='utf-8'), ensure_ascii=False, indent=1)
    print(len(os.listdir(pages)), 'images,', sum(len(v) for v in truth.values()), 'texts')


if __name__ == '__main__':
    main(sys.argv[1])
