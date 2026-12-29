#!/usr/bin/env python3
"""Stands in for GitHub in the emulator test.

It answers the one request TV Dive makes to GitHub, "create or update file contents", the way
GitHub does: a new file is saved, a file that is already there is turned down, and only a token
that has been given access to the repo gets in. Here that is the token "test-token" and the repo
"test/reports".

usage: fake_github.py PORT OUTDIR

Files that arrive are written under OUTDIR/repo, at the path they would have in the repo.
"""
import base64
import json
import os
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT = int(sys.argv[1])
OUT = sys.argv[2]
PREFIX = "/repos/test/reports/contents/"
os.makedirs(os.path.join(OUT, "repo"), exist_ok=True)


class Handler(BaseHTTPRequestHandler):
    def answer(self, code, body):
        data = json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_PUT(self):
        length = int(self.headers.get("Content-Length", "0"))
        raw = self.rfile.read(length)
        given = self.headers.get("Authorization")
        with open(os.path.join(OUT, "requests.log"), "a") as log:
            # The token itself is never written down, only whether it was the right one.
            log.write("PUT %s token=%s bytes=%d\n" % (self.path, "right" if given == "Bearer test-token" else "wrong", length))
        if given != "Bearer test-token":
            return self.answer(401, {"message": "Bad credentials", "status": "401"})
        if not self.path.startswith(PREFIX):
            return self.answer(404, {"message": "Not Found", "status": "404"})
        path = self.path[len(PREFIX):]
        if ".." in path or path.startswith("/") or not path:
            return self.answer(422, {"message": "path contains a malformed path component", "status": "422"})
        try:
            body = json.loads(raw)
            content = base64.b64decode(body["content"], validate=True)
            message = body["message"]
        except Exception as error:
            return self.answer(422, {"message": "Invalid request: %s" % error, "status": "422"})
        target = os.path.join(OUT, "repo", path)
        if os.path.exists(target):
            return self.answer(422, {"message": "Invalid request.\n\n\"sha\" wasn't supplied.", "status": "422"})
        os.makedirs(os.path.dirname(target), exist_ok=True)
        with open(target, "wb") as file:
            file.write(content)
        self.answer(201, {"content": {"path": path}, "commit": {"message": message}})

    def log_message(self, *args):
        pass


ThreadingHTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
