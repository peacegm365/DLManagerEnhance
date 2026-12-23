from hashlib import sha1, shake_256
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import re

payload = shake_256(b'dlmen-jni-smoke').digest(2_500_000)

def encode(value):
    if isinstance(value, int):
        return b'i' + str(value).encode() + b'e'
    if isinstance(value, bytes):
        return str(len(value)).encode() + b':' + value
    return b'd' + b''.join(encode(k) + encode(value[k]) for k in sorted(value)) + b'e'

class Handler(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'

    def serve(self, body):
        if self.path != '/payload.bin':
            self.send_error(404)
            return
        start, end = 0, len(payload) - 1
        request = self.headers.get('Range')
        if request:
            m = re.fullmatch(r'bytes=(\d+)-(\d*)', request)
            if not m:
                self.send_error(416)
                return
            start = int(m[1])
            if m[2]:
                end = min(end, int(m[2]))
            if start > end:
                self.send_error(416)
                return
        self.send_response(206 if request else 200)
        self.send_header('Content-Length', str(end + 1 - start))
        self.send_header('Accept-Ranges', 'bytes')
        self.send_header('ETag', '"dlmen-fixture-1"')
        if request:
            self.send_header('Content-Range', f'bytes {start}-{end}/{len(payload)}')
        self.end_headers()
        if body:
            try:
                self.wfile.write(payload[start:end+1])
            except OSError:
                pass

    def do_GET(self):
        self.serve(True)

    def do_HEAD(self):
        self.serve(False)

    def log_message(self, *args):
        pass

with ThreadingHTTPServer(('127.0.0.1', 0), Handler) as server:
    url = f'http://127.0.0.1:{server.server_port}/payload.bin'
    piece = 65536
    torrent = {b'url-list': url.encode(), b'info': {b'length': len(payload), b'name': b'payload.bin',
                 b'piece length': piece, b'pieces': b''.join(sha1(payload[i:i+piece]).digest()
                 for i in range(0, len(payload), piece))}}
    Path('payload.bin').write_bytes(payload)
    Path('fixture.torrent').write_bytes(encode(torrent))
    Path('url').write_text(url)
    server.serve_forever()
