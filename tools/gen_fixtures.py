"""Genera las muestras de prueba de la app ejecutando el codificador HTML real
(HTML/index.html#selftest) en Edge/Chrome headless.

Uso:  python tools/gen_fixtures.py
Salida: APKcode/app/src/test/resources/fixtures/<caso>/...
"""
import base64, http.server, json, os, shutil, subprocess, sys, threading, tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
HTML_DIR = os.path.join(ROOT, "HTML")
OUT = os.path.join(ROOT, "APKcode", "app", "src", "test", "resources", "fixtures")
BROWSERS = [
    r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe",
    r"C:\Program Files\Google\Chrome\Application\chrome.exe",
]
result = {}
done = threading.Event()


class Handler(http.server.SimpleHTTPRequestHandler):
    def __init__(self, *a, **kw):
        super().__init__(*a, directory=HTML_DIR, **kw)

    def do_POST(self):
        n = int(self.headers.get("Content-Length", 0))
        result["data"] = json.loads(self.rfile.read(n))
        self.send_response(200)
        self.end_headers()
        done.set()

    def log_message(self, *a):
        pass


def main():
    srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    port = srv.server_address[1]
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    browser = next(b for b in BROWSERS if os.path.exists(b))
    profile = tempfile.mkdtemp()
    proc = subprocess.Popen([browser, "--headless=new", "--disable-gpu", f"--user-data-dir={profile}",
                             f"http://127.0.0.1:{port}/index.html#selftest"])
    ok = done.wait(300)
    proc.kill()
    srv.shutdown()
    if not ok:
        sys.exit("Sin respuesta del navegador")
    data = result["data"]
    if isinstance(data, dict) and "error" in data:
        sys.exit("Error en el navegador: " + data["error"])
    shutil.rmtree(OUT, ignore_errors=True)
    for case in data:
        d = os.path.join(OUT, case["id"])
        os.makedirs(d)
        with open(os.path.join(d, "original.bin"), "wb") as f:
            f.write(base64.b64decode(case["original"]))
        with open(os.path.join(d, "meta.txt"), "w", encoding="utf-8") as f:
            f.write(case["name"] + "\n" + case["password"] + "\n")
        for i, url in enumerate(case["frames"]):
            with open(os.path.join(d, f"frame_{i:03d}.png"), "wb") as f:
                f.write(base64.b64decode(url.split(",", 1)[1]))
        print(case["id"], len(case["frames"]), "partes")


if __name__ == "__main__":
    main()
