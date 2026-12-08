from flask import request


WEBVIEW_ORIGIN = "http://appassets.androidplatform.net"
WEBVIEW_METHODS = {
    "/api/v1/mission/current": "GET",
    "/api/v1/mission/next": "POST",
    "/api/v1/game/state": "GET",
    "/api/v1/game/water": "POST",
    "/api/v1/game/nutrients": "POST",
}
WEBVIEW_HEADERS = frozenset({"content-type", "x-client-id"})


def allow_webview_cors(response):
    method = WEBVIEW_METHODS.get(request.path)
    if method is None:
        return response

    response.vary.add("Origin")
    preflight = request.method == "OPTIONS"
    if preflight:
        response.vary.add("Access-Control-Request-Method")
        response.vary.add("Access-Control-Request-Headers")

    if request.headers.get("Origin") != WEBVIEW_ORIGIN:
        return response

    if preflight:
        requested_headers = {
            header.strip().lower()
            for header in request.headers.get("Access-Control-Request-Headers", "").split(",")
            if header.strip()
        }
        if (
            not 200 <= response.status_code < 300
            or request.headers.get("Access-Control-Request-Method") != method
            or not requested_headers <= WEBVIEW_HEADERS
        ):
            return response
        response.headers["Access-Control-Allow-Methods"] = method
        response.headers["Access-Control-Allow-Headers"] = "Content-Type, X-Client-Id"
    elif request.method != method:
        return response

    response.headers["Access-Control-Allow-Origin"] = WEBVIEW_ORIGIN
    return response
