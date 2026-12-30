"""把每一頁找到的文字範圍（areas.json，只有座標）裁成 ML Kit 要讀的圖。用法：prep.py 頁面資料夾 輸出資料夾"""
import json, os, sys
import numpy as np
from PIL import Image, ImageFilter

CELL = 48


def crop(im, box, scale, pad):
    x0, y0, x1, y1 = box
    p = round(pad * min(x1 - x0, y1 - y0))
    x0, y0, x1, y1 = max(0, x0 - p), max(0, y0 - p), min(im.width, x1 + p), min(im.height, y1 + p)
    piece = im.crop((x0, y0, x1, y1)).resize((round((x1 - x0) * scale), round((y1 - y0) * scale)), Image.BICUBIC)
    # 太高的圖會被切成幾段讀，兩邊補白
    m = 16
    w = max(piece.width + 2 * m, (piece.height + 2 * m + 1) // 2)
    out = Image.new('L', (w, piece.height + 2 * m), 255)
    left = (w - piece.width) // 2
    out.paste(piece, (left, m))
    return out, dict(x=x0, y=y0, scale=scale, left=left, top=m)


def runs(mask, gap=0):
    found, start = [], None
    for i, v in enumerate(list(mask) + [False]):
        if v and start is None: start = i
        if not v and start is not None:
            if found and start - found[-1][1] <= gap: found[-1][1] = i
            else: found.append([start, i])
            start = None
    return found


def ink_of(gray):
    a = np.asarray(gray, dtype=np.float32)
    dark = a < 128
    # 白字黑底：反過來
    return dark if dark.mean() < .5 else ~dark, dark.mean() >= .5


def without_edges(ink):
    """對話框的線、圖的線條會碰到裁切的邊；字不會。把連到邊上的都去掉。"""
    h, w = ink.shape
    gone = np.zeros_like(ink)
    todo = [(y, x) for y in range(h) for x in (0, w - 1)] + [(y, x) for x in range(w) for y in (0, h - 1)]
    while todo:
        y, x = todo.pop()
        if gone[y, x] or not ink[y, x]: continue
        gone[y, x] = True
        for v in range(max(0, y - 1), min(h, y + 2)):
            for u in range(max(0, x - 1), min(w, x + 2)):
                if ink[v, u] and not gone[v, u]: todo.append((v, u))
    return ink & ~gone


def columns(ink, hint):
    """直排的每一欄（由右到左）和字的大小；是橫排時回傳 None。[hint] 是整頁讀過一次的 ML Kit 說的方向和大小。"""
    xs, ys = ink.sum(0) > 0, ink.sum(1) > 0
    if not xs.any(): return None
    cols, rows = runs(xs), runs(ys)
    vertical = hint['vertical']
    if vertical is not True:
        # 看起來像直排：欄和欄之間的空比字和字之間的空大。ML Kit 說是橫排時，要很明顯才不聽它的
        between = lambda r: float(np.median([b[0] - a[1] for a, b in zip(r, r[1:])])) if len(r) > 1 else None
        x, y = between(cols), between(rows)
        if x is None or y is None:
            vertical = vertical is None and (rows[-1][1] - rows[0][0]) > (cols[-1][1] - cols[0][0]) * 1.5
        else:
            vertical = x > y * (1.2 if vertical is None else 1.4)
    if not vertical: return None
    size = hint['size'] or float(np.percentile([b - a for a, b in cols], 80))
    # 一個字左右兩半分開的併回去；注音（振假名）和碎屑那種細的欄不要
    merged = []
    for c in cols:
        if merged and c[1] - merged[-1][0] <= size * 1.1: merged[-1][1] = c[1]
        else: merged.append(list(c))
    wide = [b - a for a, b in merged if b - a > size * .6]
    if wide: size = max(wide) if len(wide) < 3 else float(np.percentile(wide, 75))
    keep = []
    for a, b in merged:
        tall = runs(ink[:, a:b].sum(1) > 0)
        if b - a >= size * .62: keep.append((a, b))
        elif b - a < size * .3 and tall[-1][1] - tall[0][0] > size * .8: keep.append((a, b))  # 整欄都是「……」或「ー」
    return (keep[::-1], float(size)) if size >= 10 and keep else None


def cells(ink, cols, size):
    """每一欄切成一個一個字。直排的字距固定，所以整塊共用一個字距，找切過的筆畫最少的切法。"""
    profiles = []
    for a, b in cols:
        col = ink[:, a:b].sum(1) / size
        ys = np.nonzero(col)[0]
        profiles.append((col, int(ys[0]), int(ys[-1]) + 1) if len(ys) else None)

    def cut(profile, pitch):
        col, first, end = profile
        n = end + round(pitch) + 2
        cost = np.concatenate([col, np.zeros(n)])[:n]
        best, back = np.full(n, 1e9), np.full(n, -1)
        for y in range(max(0, round(first - pitch * .5)), first + 1): best[y] = 0
        steps = np.arange(max(2, round(pitch * .78)), round(pitch * 1.25) + 1)
        penalty = 6 * ((steps - pitch) / pitch) ** 2
        for y in range(first + 1, n):
            at = y - steps
            ok = at >= 0
            if not ok.any(): continue
            v = best[at[ok]] + penalty[ok]
            k = int(np.argmin(v))
            if v[k] + cost[y] < best[y]: best[y] = v[k] + cost[y]; back[y] = at[ok][k]
        y = end + int(np.argmin(best[end:]))
        total, cuts = best[y], [y]
        while back[y] >= 0: y = int(back[y]); cuts.append(y)
        return total, cuts[::-1]

    chosen = None
    for ratio in np.arange(.94, 1.27, .03):
        pitch = size * ratio
        done = [cut(p, pitch) if p else (0, []) for p in profiles]
        n = sum(max(0, len(c) - 1) for _, c in done)
        # 字距越大切越少刀，要除以刀數才公平
        score = sum(t for t, _ in done) / max(1, n)
        if chosen is None or score < chosen[0] - 1e-6: chosen = (score, done)
    return [[(max(0, a), b) for a, b in zip(c, c[1:])] for _, c in chosen[1]]


def reflow(im, box, hint, cell=CELL):
    x0, y0, x1, y1 = box
    # 找到的範圍常常少了最後一個字：上下多留一點
    y0, y1 = min(y0, hint['top']), max(y1, hint['bottom'])
    if hint['size']: y0, y1 = y0 - round(hint['size'] * .4), y1 + round(hint['size'] * .4)
    p = max(6, round(.1 * min(x1 - x0, y1 - y0)))
    x0, y0, x1, y1 = max(0, x0 - p), max(0, y0 - p), min(im.width, x1 + p), min(im.height, y1 + p)
    gray = im.crop((x0, y0, x1, y1))
    ink, inverted = ink_of(gray)
    faint = np.asarray(gray) < 200
    ink = ink & without_edges(faint if not inverted else np.asarray(gray) > 55)
    found = columns(ink, hint)
    if not found or not found[0]: return None
    cols, size = found
    a = np.asarray(gray).copy()
    if inverted: a = 255 - a
    # 只留字附近的像素，去掉的線條和網點變成白的
    near = np.asarray(Image.fromarray(ink.astype(np.uint8) * 255).filter(ImageFilter.MaxFilter(3))) > 0
    a = np.where(near, a, 255).astype(np.uint8)
    lines = []
    for (ca, cb), cut in zip(cols, cells(ink, cols, size)):
        row = []
        for ya, yb in cut:
            sub = ink[ya:yb, ca:cb]
            yy, xx = np.nonzero(sub)
            if not len(yy): continue
            t, u, l, r = ya + yy.min(), ya + yy.max() + 1, ca + xx.min(), ca + xx.max() + 1
            glyph = Image.fromarray(a[t:u, l:r])
            # 直的「ー」「…」「〜」轉成橫的
            # （「！」下面有一個點、中間斷一次，不轉）
            turn = (r - l) < size * .3 and (u - t) > size * .55 and len(runs(sub.sum(1) > 0)) != 2
            f = cell * .9 / size
            g = glyph.resize((max(1, round(glyph.width * f)), max(1, round(glyph.height * f))), Image.BICUBIC)
            if turn: g = g.transpose(Image.ROTATE_90)
            square = Image.new('L', (max(cell, g.width), cell), 255)
            if turn: at = ((square.width - g.width) // 2, (cell - g.height) // 2)
            else:
                # 保留字在格子裡的位置（、。っ 靠它分辨）；直排的小字和標點靠右上，橫排靠左下
                middle = (ca + cb) / 2
                dx = round(((l + r) / 2 - middle) * f + cell / 2 - g.width / 2)
                dy = round((cell - g.height) / 2)
                if r - l < size * .8 and (l + r) / 2 - middle > size * .05: dy = cell - g.height - 3; dx = round(cell * .12)
                at = (max(0, min(square.width - g.width, dx)), max(0, min(cell - g.height, dy)))
            square.paste(g, at)
            row.append(square)
        if row: lines.append((row, (x0 + ca, y0 + 0, x0 + cb, y0 + gray.height)))
    return lines


def compose(lines, cell=CELL, gap=.55):
    m, step = 24, round(cell * (1 + gap))
    w = max(sum(c.width for c in row) for row, _ in lines) + 2 * m
    h = step * len(lines) + 2 * m
    out = Image.new('L', (max(w, (h + 1) // 2, 64), h), 255)
    rows = []
    for i, (row, box) in enumerate(lines):
        x, y = m, m + i * step
        for c in row: out.paste(c, (x, y)); x += c.width
        rows.append(dict(top=y - step * .2, bottom=y + cell + step * .2, box=[int(v) for v in box]))
    return out, rows


def main(pages, target):
    areas = json.load(open(os.path.join(os.path.dirname(os.path.abspath(__file__)), 'areas.json')))
    os.makedirs(target, exist_ok=True)
    manifest = {}
    for CELL, (page, a) in ((c, x) for c in (32, 48, 64) for x in areas.items()):
        im = Image.open(os.path.join(pages, page + '-web.jpg')).convert('L')
        def put(variant, i, image, info):
            name = f'{page}__{variant}__{i:02d}'
            image.save(os.path.join(target, name + '.png')); manifest[name] = dict(page=page, variant=variant, area=i, **info)
        both = a['texts'] + a['free']
        atlas = []
        for i, box in enumerate(both):
            lines = reflow(im, box, a['hints'][i], CELL)
            if not lines: continue
            if CELL == 48: manifest[f'{page}__reflow__{i:02d}'] = dict(page=page, variant='reflow', area=i, box=box)
            atlas += lines
        # 整頁的字排成一張圖，只要多讀一次
        if atlas:
            image, rows = compose(atlas, CELL); put(f'atlas{CELL}', 0, image, dict(rows=rows))
    json.dump(manifest, open(os.path.join(target, 'manifest.json'), 'w'))
    print(len(manifest), 'images')


if __name__ == '__main__': main(*sys.argv[1:])
