"""One pair per standalone service. No media, files or general message endpoints."""
import argparse
import asyncio
import hmac
import os
import re
import secrets
import stat
import time

from aiohttp import web


def service(mac, phone, *, clock=time.monotonic, wait=6):
    roles = {"join": phone, "offer": mac, "answer": phone}
    messages = {}
    seen = set()
    changed = asyncio.Event()
    expires = 0
    waiting = set()

    def expire(rid):
        if messages and messages['join']['id'] == rid:
            messages.clear()

    async def exchange(request):
        nonlocal changed, expires
        op = request.match_info["stage"]
        reader = request.path.startswith("/v1/wait/")
        token = roles[op]
        if reader:
            token = mac if token == phone else phone
        auth = request.headers.get("Authorization", "").encode()
        if not hmac.compare_digest(auth, ("Bearer " + token).encode()):
            raise web.HTTPForbidden()
        if request.content_type != "application/json" or request.headers.get("Content-Encoding"):
            raise web.HTTPBadRequest()
        try:
            msg = await request.json()
        except ValueError:
            raise web.HTTPBadRequest() from None
        keys = {"id"} if reader else {"id", "box"}
        if not isinstance(msg, dict) or msg.keys() != keys or not isinstance(msg["id"], str):
            raise web.HTTPBadRequest()
        rid = msg["id"]
        if not (reader and op == "join" and rid == "") and not re.fullmatch("[a-f0-9]{40}", rid):
            raise web.HTTPBadRequest()

        def current():
            if clock() >= expires:
                messages.clear()
            stored = messages.get(op)
            if stored and ((stored["id"] != rid) if op == "join" else (stored["id"] == rid)):
                return stored

        if reader:
            if op in waiting:
                raise web.HTTPTooManyRequests()
            if not current() and wait:
                waiting.add(op)
                try:
                    await asyncio.wait_for(changed.wait(), wait)
                except TimeoutError:
                    pass
                finally:
                    waiting.remove(op)
            stored = current()
            if stored:
                return web.json_response(stored, headers={"Cache-Control": "no-store"})
            return web.Response(status=204)
        box = msg["box"]
        if (not isinstance(box, str) or len(box) % 2 or not re.fullmatch("[a-f0-9]+", box)
                or not (len(box) in (64, 72) if op == "join" else 128 <= len(box) <= 98360)):
            raise web.HTTPBadRequest()
        if clock() >= expires:
            messages.clear()
        if messages.get(op) == msg:  # Retry after lost HTTP acknowledgement.
            return web.Response(status=204)
        if op == "join":
            if rid in seen or (messages and "answer" not in messages):
                raise web.HTTPConflict()
            if len(seen) >= 4:
                raise web.HTTPTooManyRequests()
            seen.add(rid)
            messages.clear()
            expires = clock() + 45
            asyncio.get_running_loop().call_later(45, expire, rid)
        else:
            prior = "join" if op == "offer" else "offer"
            if op in messages or prior not in messages or messages[prior]["id"] != rid:
                raise web.HTTPConflict()
        messages[op] = msg
        changed.set()
        changed = asyncio.Event()
        return web.Response(status=204)

    app = web.Application(client_max_size=102400, handler_args={"auto_decompress": False})
    for path in ("/v1/", "/v1/wait/"):
        app.router.add_post(path + "{stage:join|offer|answer}", exchange)
    return app


def provision(path):
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "w", encoding="ascii") as file:
        for _ in range(2):
            print(secrets.token_hex(32), file=file)


def credentials(path):
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW), encoding="ascii") as file:
        info = os.fstat(file.fileno())
        if not stat.S_ISREG(info.st_mode) or info.st_mode & 0o077:
            raise PermissionError("use a private credentials file")
        entries = file.read(131).splitlines()
        if (len(entries) != 2 or entries[0] == entries[1] or
                not all(re.fullmatch("[0-9a-f]{64}", item) for item in entries)):
            raise ValueError("invalid credentials file")
        return tuple(entries)


if __name__ == "__main__":
    cli = argparse.ArgumentParser()
    cli.add_argument("--credentials", required=True)
    cli.add_argument("--init", action="store_true", help="create a new private token file and exit")
    cli.add_argument("--port", type=int, default=8796)
    args = cli.parse_args()
    if args.init:
        provision(args.credentials)
    else:
        web.run_app(service(*credentials(args.credentials)), host="127.0.0.1", port=args.port,
                    access_log=None, shutdown_timeout=2)
