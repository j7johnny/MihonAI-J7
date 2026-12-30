#!/usr/bin/env bash
# 執行時才下載圖片，不放進 repo。
#   《ブラックジャックによろしく》佐藤秀峰（https://densho810.com/free/ 的二次利用規約）
#   Pepper&Carrot by David Revoy（CC BY 4.0，https://www.peppercarrot.com）
set -euo pipefail
mkdir -p pages work
curl -sSfL --retry 3 -o work/bj.zip https://densho810.com/free/dl/001bj.zip
unzip -q -o work/bj.zip -d work/bj; rm work/bj.zip
pdf=$(find work/bj -iname '*.pdf' -not -path '*__MACOSX*' | sort | head -1)
find work/bj -type f | head -20; pdfinfo "$pdf"; pdfimages -list "$pdf" | sed -n '1,8p'
total=$(pdfinfo "$pdf" | awk '/^Pages/{print $2}')
# 固定間隔取頁，不挑對哪個引擎有利的
for ((n = 10; n <= total - 5; n += 5)); do
  id=$(printf '%03d' "$n")
  pdftoppm -f "$n" -l "$n" -singlefile -scale-to 1600 -jpeg -jpegopt quality=90 "$pdf" "pages/bj$id-web"
  pdftoppm -f "$n" -l "$n" -singlefile -scale-to 2400 -jpeg -jpegopt quality=92 "$pdf" "pages/bj$id-large"
done
curl -sSfL https://www.peppercarrot.com/0_sources/episodes-v1.json -o work/episodes.json
for episode in 03 05 06 08 09 11 13 15 17 19 21 23; do
  name=$(jq -r --arg e "ep${episode}_" '.[].name | select(startswith($e))' work/episodes.json)
  for page in 02 04; do
    curl -sSfL --retry 3 -o "pages/pc$episode-$page-web.jpg" \
      "https://www.peppercarrot.com/0_sources/$name/low-res/ja_Pepper-and-Carrot_by-David-Revoy_E${episode}P$page.jpg"
  done
done
ls pages | wc -l; du -sh pages
