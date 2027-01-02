"""把 OcrLabTest 讀到的字和正確文字比，印出 Markdown 的報告。用法：ocr_score.py 工作資料夾

每一頁的辨識：正確文字的每一個方塊，到讀出來的字裡找最像的一段（不管位置），算差幾個字。
  「分段後」是到每一塊（App 當成一句話交給翻譯模型的單位）裡找，拆錯、併錯也算錯；
  「整頁」是把整頁讀到的字接起來找，只看有沒有讀對。
條漫的接縫：以沒有切的長條讀到的結果當參考，看被切口切到的那幾塊，切開後各讀各的、以及接起來再讀，各差多少。
只比文字和數字，不比標點、空格和英文大小寫。
"""
import collections
import glob
import json
import os
import sys
import unicodedata


def norm(text):
    text = unicodedata.normalize('NFKC', text).lower()
    return ''.join(c for c in text if c.isalnum())


def inside(pattern, text):
    """[pattern] 和 [text] 裡最像的一段差幾個字（text 的前後可以不用）。"""
    previous = [0] * (len(text) + 1)
    for i, a in enumerate(pattern, 1):
        row = [i]
        for j, b in enumerate(text, 1):
            row.append(min(previous[j] + 1, row[-1] + 1, previous[j - 1] + (a != b)))
        previous = row
    return min(previous)


def distance(a, b):
    previous = list(range(len(b) + 1))
    for i, x in enumerate(a, 1):
        row = [i]
        for j, y in enumerate(b, 1):
            row.append(min(previous[j] + 1, row[-1] + 1, previous[j - 1] + (x != y)))
        previous = row
    return previous[-1]


def percent(part, whole):
    return f'{part / whole:.1%}' if whole else '—'


def load(work):
    results = {}
    for path in glob.glob(os.path.join(work, 'ocr', '*.json')):
        kind, language, name, *rest = os.path.basename(path)[:-5].split('__')
        part = int(rest[0]) if len(rest) == 2 else None
        results[(kind, language, name, part, rest[-1])] = json.load(open(path, encoding='utf-8'))
    return results


def pages(results, truth, out):
    out.append('## 每一頁的辨識\n')
    out.append('| 語言 | 文字辨識 | 頁 | 字數 | 錯字率（分段後） | 錯字率（整頁） | 完全沒讀到的方塊 | 每頁毫秒 |')
    out.append('|---|---|---|---|---|---|---|---|')
    examples = collections.defaultdict(list)
    groups = collections.defaultdict(list)
    for (kind, language, name, part, ocr), result in sorted(results.items()):
        if kind == 'page': groups[(language, ocr)].append((f'{name}__{part:02d}', result))
    for (language, ocr), items in sorted(groups.items()):
        total = blocked = paged = missed = boxes = 0
        for name, result in items:
            blocks = [norm(b['text']) for b in result['blocks']]
            whole = ''.join(blocks)
            for text in truth.get(f'page__{language}__{name}', []):
                wanted = norm(text)
                if not wanted: continue
                boxes += 1
                total += len(wanted)
                in_block = min([inside(wanted, b) for b in blocks] or [len(wanted)])
                in_page = min(inside(wanted, whole), len(wanted))
                blocked += min(in_block, len(wanted))
                paged += in_page
                if in_page >= len(wanted) * 0.8: missed += 1
                if in_block:
                    best = min(blocks, key=lambda b: inside(wanted, b), default='')
                    examples[(language, ocr)].append((in_block, name, wanted, best))
        ms = sorted(r['ms'] for _, r in items)
        out.append(
            f'| {language} | {ocr} | {len(items)} | {total} | {percent(blocked, total)} | {percent(paged, total)} '
            f'| {missed}／{boxes} | {ms[len(ms) // 2]} |',
        )
    out.append('')
    for (language, ocr), found in sorted(examples.items()):
        out.append(f'<details><summary>{language}／{ocr}：差最多的幾個</summary>\n')
        out.append('| 頁 | 差幾個字 | 正確 | 讀到的那一塊 |')
        out.append('|---|---|---|---|')
        for errors, name, wanted, best in sorted(found, reverse=True)[:12]:
            out.append(f'| {name} | {errors} | {wanted} | {best} |')
        out.append('\n</details>\n')


def lines_in(blocks, box, dy, skip=()):
    """[blocks] 裡落在 [box]（長條的座標）裡的每一行：(上緣, 左緣, 字)。[dy]：這張圖在長條上從哪一列開始。"""
    found = []
    for block in blocks:
        if block['box'] in skip: continue
        for line in block['lines']:
            left, top, right, bottom = line['box']
            top, bottom = top + dy, bottom + dy
            w = min(right, box[2] + 10) - max(left, box[0] - 10)
            h = min(bottom, box[3] + 10) - max(top, box[1] - 10)
            if w > 0 and h > 0 and w * h > 0.5 * (right - left) * (bottom - top): found.append((top, left, line['text']))
    return found


def text_of(lines):
    # 同一列的字（上緣差不到半行）由左到右
    lines = sorted(lines)
    return norm(''.join(text for _, _, text in lines))


def seams(results, out):
    out.append('## 條漫的接縫\n')
    out.append('參考答案是沒有切的長條讀到的結果。「被切到的」是參考答案裡跨過切口的每一塊字。\n')
    out.append(
        '| 語言 | 長條 | 文字辨識 | 切口 | 被切到的塊（字數） | 有標記被切到 | 判定是同一條 | 接起來有讀到 | 換上去 '
        '| 錯字率：各讀各的 | 錯字率：接起來 |',
    )
    out.append('|---|---|---|---|---|---|---|---|---|---|---|')
    strips = collections.defaultdict(dict)
    for (kind, language, name, part, ocr), result in results.items():
        if kind == 'strip': strips[(language, name, ocr)][part] = result
    totals = collections.defaultdict(lambda: collections.Counter())
    examples = []
    for (language, name, ocr), parts in sorted(strips.items()):
        full = results.get(('full', language, name, None, ocr))
        if full is None: continue
        count = collections.Counter()
        top = 0
        for part in sorted(parts):
            upper, lower = parts[part], parts.get(part + 1)
            boundary = top + upper['height']
            if lower is None: break
            seam = lower['seam'] or {}
            count['seams'] += 1
            count['continues'] += bool(seam.get('continues'))
            cut = [b for b in full['blocks'] if b['box'][1] < boundary - 3 and b['box'][3] > boundary + 3]
            count['seams with cut text'] += bool(cut)
            count['continues with cut text'] += bool(cut) and bool(seam.get('continues'))
            for block in cut:
                wanted = norm(block['text'])
                if not wanted: continue
                box = block['box']
                count['blocks'] += 1
                count['chars'] += len(wanted)
                flagged = [b for b in upper['cutBottom'] if b[3] + top > box[1]] + \
                    [b for b in lower['cutTop'] if b[1] + boundary < box[3]]
                count['flagged'] += bool(flagged)
                apart = lines_in(upper['blocks'], box, top) + lines_in(lower['blocks'], box, boundary)
                error_apart = min(distance(wanted, text_of(apart)), len(wanted))
                count['errors apart'] += error_apart
                joined = lines_in(seam.get('blocks', []), box, boundary - seam.get('above', 0))
                count['read'] += bool(joined)
                error_joined = error_apart
                if seam.get('replaces') and joined:
                    count['replaced'] += 1
                    # 換上去之後，兩張圖自己被切到的那幾塊不畫了，其他的照舊
                    rest = lines_in(upper['blocks'], box, top, upper['cutBottom']) + \
                        lines_in(lower['blocks'], box, boundary, lower['cutTop'])
                    kept = [r for r in rest if not any(abs(r[0] - j[0]) < 8 and abs(r[1] - j[1]) < 8 for j in joined)]
                    error_joined = min(distance(wanted, text_of(joined + kept)), len(wanted))
                count['errors joined'] += error_joined
                if error_joined:
                    examples.append((error_joined, language, name, part, wanted, text_of(apart), text_of(joined)))
            top = boundary
        out.append(
            f"| {language} | {name} | {ocr} | {count['seams']} | {count['blocks']}（{count['chars']}） "
            f"| {count['flagged']} | {count['continues with cut text']}／{count['seams with cut text']} 個切口 "
            f"| {count['read']} | {count['replaced']} | {percent(count['errors apart'], count['chars'])} "
            f"| {percent(count['errors joined'], count['chars'])} |",
        )
        totals[(language, 'w720' in name, ocr)].update(count)
    out.append('')
    out.append('| 合計 | 文字辨識 | 被切到的塊 | 有標記 | 換上去 | 錯字率：各讀各的 | 錯字率：接起來 | 沒有字被切到的切口也判定同一條 |')
    out.append('|---|---|---|---|---|---|---|---|')
    for (language, small, ocr), count in sorted(totals.items()):
        plain = count['seams'] - count['seams with cut text']
        out.append(
            f"| {language}{'，720 寬' if small else ''} | {ocr} | {count['blocks']} | {count['flagged']} | {count['replaced']} "
            f"| {percent(count['errors apart'], count['chars'])} | {percent(count['errors joined'], count['chars'])} "
            f"| {count['continues'] - count['continues with cut text']}／{plain} |",
        )
    out.append('\n<details><summary>接起來之後還是不對的</summary>\n')
    out.append('| 差幾個字 | 長條 | 切口 | 參考答案 | 各讀各的 | 接起來讀到的 |')
    out.append('|---|---|---|---|---|---|')
    for errors, language, name, part, wanted, apart, joined in sorted(examples, reverse=True)[:40]:
        out.append(f'| {errors} | {language} {name} | {part} | {wanted} | {apart} | {joined} |')
    out.append('\n</details>\n')


def controls(results, out):
    """一般漫畫相鄰的兩頁不該被接在一起：OcrLabTest 只接同一條的，所以這裡看的是切口以外的情況有沒有被記下來。"""
    pairs = [(key, r['seam']) for key, r in results.items() if key[0] == 'page' and r.get('seam')]
    if not pairs: return
    joined = sum(bool(s['continues']) for _, s in pairs)
    out.append(f'一般漫畫相鄰的兩頁：{len(pairs)} 對裡 {joined} 對被判定成同一條（應該是 0）。\n')


def main(work):
    truth = json.load(open(os.path.join(work, 'truth.json'), encoding='utf-8'))
    results = load(work)
    out = ['# 文字辨識實驗\n']
    pages(results, truth, out)
    seams(results, out)
    controls(results, out)
    print('\n'.join(out))


if __name__ == '__main__':
    main(sys.argv[1])
