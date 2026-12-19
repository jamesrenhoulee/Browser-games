# English ⇄ Mandarin (offline)

Local translator. Chinese output always shows pinyin (with tone marks) under each character; Chinese input is annotated too.

## Setup
```
pip install -r requirements.txt
python app.py --install-models     # one-time download (~100 MB each way), then fully offline
python app.py                      # opens http://127.0.0.1:8765
```
Already have `.argosmodel` files (en→zh, zh→en from argosopentech)? `python app.py --install-models a.argosmodel b.argosmodel`.

Notes: translation by Argos Translate (OpenNMT, Simplified Chinese), pinyin by pypinyin. The 🔊 buttons use your OS/browser speech voices (zh-CN voice must be installed for offline Chinese audio).
