"""One short-lived exchange per USB bootstrap. No stream or message proxy."""
import asyncio
import hmac
import json

from aiohttp import web

from .protocol import compact


def proof(key, message):
    return hmac.digest(key, message.encode(), "sha256").hex()


def validate(key, body, tag):
    if not isinstance(body, str) or not isinstance(tag, str) or len(body) > 8192:
        raise ValueError('bad envelope')
    if not hmac.compare_digest(tag.encode(), proof(key, "answer:" + body).encode()):
        raise PermissionError('unpaired')
    if compact(body, "answer") != body:
        raise ValueError('unexpected fields')
    return body


def parse_reply(key, data):
    if len(data) > 12288:
        raise ValueError('oversized')
    msg = json.loads(data)
    if not isinstance(msg, dict) or msg.keys() != {"answer", "proof"}:
        raise ValueError('unexpected envelope')
    return validate(key, msg["answer"], msg["proof"])


def exchange(key, offer):
    app = web.Application(client_max_size=8192)
    result = asyncio.get_running_loop().create_future()

    async def fetch(request):
        if not hmac.compare_digest(request.headers.get("Authorization", "").encode(),
                                   proof(key, "get").encode()):
            raise web.HTTPForbidden()
        return web.Response(text=offer, headers={
            "X-Proof": proof(key, "offer:" + offer), "Cache-Control": "no-store"
        })

    async def answer(request):
        if request.content_type != "text/plain" or request.headers.get("Content-Encoding"):
            raise web.HTTPBadRequest()
        try:
            body = (await request.read()).decode("ascii")
            validate(key, body, request.headers.get("Authorization", ""))
        except PermissionError:
            raise web.HTTPForbidden() from None
        except (ValueError, IndexError):
            raise web.HTTPBadRequest() from None
        if result.done():
            raise web.HTTPConflict()
        result.set_result(body)
        return web.Response(status=204)

    app.router.add_post("/answer", answer)
    app.router.add_get("/offer", fetch, allow_head=False)
    return app, result
