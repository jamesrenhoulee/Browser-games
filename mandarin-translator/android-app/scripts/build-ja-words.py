#!/usr/bin/env python3
"""Builds data/words-ja.txt (word<TAB>reading<TAB>English<TAB>level) for the app's Japanese Learn tab.

Word list + readings + JLPT level: npm package @polyglot-bundles/ja-jlpt-syllabi (MIT).
English glosses:                   JMdict (EDRDG, CC BY-SA 4.0) via the PyPI package jamdict-data.
Usage: build-ja-words.py <jlpt-syllabus.json> <jamdict.db> <out.txt>
"""
import json, re, sqlite3, sys

src, db, out = sys.argv[1:4]
LEVEL = {'chapter-n5-n4': 'N5-N4', 'chapter-n3': 'N3', 'chapter-n2': 'N2', 'chapter-n1': 'N1'}
c = sqlite3.connect(db)

def glosses(idseqs):
    best = []
    for idseq in idseqs:
        senses = c.execute("select ID from Sense where idseq=? order by ID", (idseq,)).fetchall()
        parts = []
        for (sid,) in senses[:3]:
            g = [t for (t,) in c.execute("select text from SenseGloss where sid=? and (lang='eng' or lang is null) order by rowid", (sid,))]
            if g: parts.append(', '.join(g[:3]))
        s = '; '.join(parts)
        if s: return s
    return ''

def lookup(word, reading):
    ids = [i for (i,) in c.execute("select distinct k.idseq from Kanji k join Kana a on a.idseq=k.idseq where k.text=? and a.text=?", (word, reading))]
    if not ids:
        ids = [i for (i,) in c.execute("select distinct idseq from Kana where text=?", (reading,))] if word == reading else \
              [i for (i,) in c.execute("select distinct idseq from Kanji where text=?", (word,))]
    return glosses(ids)

d = json.load(open(src, encoding='utf-8'))
rows, seen, miss = [], set(), 0
for ch in d['children']:
    lv = LEVEL.get(ch['id'])
    if not lv: continue
    for les in ch.get('children', []):
        for st in les.get('children', []):
            if st.get('type') != 'vocabularySet': continue
            for it in st['children']:
                w = (it.get('word') or it.get('value') or '').strip()
                r = (it.get('transcription') or '').strip()
                if not w or not r or w in seen: continue
                w = re.sub(r'\s+', '', w); r = re.sub(r'\s+', '', r)
                e = lookup(w, r)
                if not e: miss += 1; continue
                seen.add(w)
                e = e.replace('\t', ' ')
                if len(e) > 80: e = e[:80].rsplit(',', 1)[0].rsplit(';', 1)[0]
                rows.append('\t'.join([w, r, e, lv]))
open(out, 'w', encoding='utf-8').write('\n'.join(rows) + '\n')
print(len(rows), 'words,', miss, 'without an English gloss (skipped)')
