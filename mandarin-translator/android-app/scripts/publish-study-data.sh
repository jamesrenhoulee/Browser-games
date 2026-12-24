#!/usr/bin/env bash
# Publishes the app's downloadable study data as assets of release "study-data":
#   words-zh.txt, words-ja.txt   (always refreshed from android-app/data/)
#   <kuromoji dictionary>.dat.gz (Japanese furigana/readings; uploaded once, from the npm package kuromoji)
set -euo pipefail
TAG=study-data
export GH_REPO="${GH_REPO:-${GITHUB_REPOSITORY:-jamesrenhoulee/Browser-games}}"
HERE="$(cd "$(dirname "$0")/.." && pwd)"
if gh release view "$TAG" >/dev/null 2>&1; then
  gh release upload "$TAG" "$HERE/data/words-zh.txt" "$HERE/data/words-ja.txt" --clobber
  exit 0
fi
W=$(mktemp -d); cd "$W"
npm pack kuromoji@0.1.2 --silent >/dev/null
tar xzf kuromoji-0.1.2.tgz
cat > NOTICE.txt <<'N'
Study data used by the Translator app.
- words-zh.txt: HSK 3.0 word list with definitions and pinyin from CC-CEDICT (CC BY-SA 4.0, https://cc-cedict.org).
- words-ja.txt: JLPT vocabulary list (npm @polyglot-bundles/ja-jlpt-syllabi, MIT) with English glosses from JMdict
  (c) Electronic Dictionary Research and Development Group, CC BY-SA 4.0, https://www.edrdg.org/jmdict/j_jmdict.html
- *.dat.gz: kuromoji.js tokenizer dictionary (Apache-2.0) built on mecab-ipadic (c) Nara Institute of Science and Technology.
N
gh release create "$TAG" --title "Study data (word lists, Japanese readings)" \
  --notes "Downloaded by the Translator app. See NOTICE.txt for sources and licences." \
  package/dict/*.dat.gz "$HERE/data/words-zh.txt" "$HERE/data/words-ja.txt" NOTICE.txt
