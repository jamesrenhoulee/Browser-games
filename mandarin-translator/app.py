#!/usr/bin/env python3
"""Offline English <-> Mandarin translator with pinyin under every character.

  python app.py --install-models   # one-time, needs internet
  python app.py                    # fully offline from here on, opens http://127.0.0.1:8765
"""
import argparse, json, re, sys, threading, webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from pypinyin import Style, pinyin

HAN = re.compile(r"([\u3400-\u4dbf\u4e00-\u9fff]+)")
HERE = Path(__file__).parent


def annotate(text: str):
    """Split text into [{t: char, p: pinyin-or-''}], using phrase context for tones/polyphones."""
    out = []
    for chunk in HAN.split(text):
        if not chunk:
            continue
        if HAN.fullmatch(chunk):
            for ch, (py,) in zip(chunk, pinyin(chunk, style=Style.TONE)):
                out.append({"t": ch, "p": py})
        else:
            out.extend({"t": ch, "p": ""} for ch in chunk)
    return out


def has_han(s):
    return bool(HAN.search(s))


def install_models(paths=()):
    import argostranslate.package as pkg
    if paths:
        for p in paths:
            pkg.install_from_path(p)
            print("installed", p)
        return
    pkg.update_package_index()
    wanted = {("en", "zh"), ("zh", "en")}
    for a in pkg.get_available_packages():
        if (a.from_code, a.to_code) in wanted:
            print("downloading", a)
            pkg.install_from_path(a.download())
    print("done")


def translate(text, src, dst):
    import argostranslate.translate as tr
    return tr.translate(text, src, dst)


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def _send(self, code, body, ctype="application/json"):
        data = body if isinstance(body, bytes) else body.encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype + "; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        if self.path in ("/", "/index.html"):
            self._send(200, (HERE / "index.html").read_bytes(), "text/html")
        else:
            self._send(404, "{}")

    def do_POST(self):
        if self.path != "/translate":
            return self._send(404, "{}")
        try:
            req = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))))
            text = req.get("text", "").strip()
            direction = req.get("direction", "auto")
            if direction == "auto":
                direction = "zh-en" if has_han(text) else "en-zh"
            if not text:
                return self._send(200, json.dumps({"direction": direction, "input": [], "output": []}))
            src, dst = direction.split("-")
            result = translate(text, src, dst)
            self._send(200, json.dumps({
                "direction": direction,
                "input": annotate(text) if src == "zh" else [],
                "output": annotate(result) if dst == "zh" else [{"t": result, "p": ""}],
                "plain": result,
            }))
        except Exception as e:
            self._send(500, json.dumps({"error": f"{type(e).__name__}: {e}"}))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--install-models", nargs="*", metavar="FILE",
                    help="download en<->zh models, or install given .argosmodel files")
    ap.add_argument("--port", type=int, default=8765)
    ap.add_argument("--no-browser", action="store_true")
    a = ap.parse_args()
    if a.install_models is not None:
        return install_models(a.install_models)
    srv = ThreadingHTTPServer(("127.0.0.1", a.port), Handler)
    url = f"http://127.0.0.1:{a.port}"
    print("Serving", url, "(Ctrl+C to quit)")
    if not a.no_browser:
        threading.Timer(0.5, lambda: webbrowser.open(url)).start()
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    sys.exit(main())
