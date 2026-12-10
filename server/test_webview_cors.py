from contextlib import closing
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from flask import Flask

from app import app, connect_db, init_db
from webview_cors import allow_webview_cors


ORIGIN = "http://appassets.androidplatform.net"
CURRENT = "/api/v1/mission/current"
NEXT = "/api/v1/mission/next"


def preflight(client, path, method, *, origin=ORIGIN, headers="content-type, x-client-id"):
    return client.options(path, headers={
        "Origin": origin,
        "Access-Control-Request-Method": method,
        "Access-Control-Request-Headers": headers,
    })


class WebViewCorsTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.database_path = Path(directory.name) / "cors.db"
        init_db(self.database_path)
        config = patch.dict(app.config, {"DATABASE_PATH": self.database_path})
        config.start()
        self.addCleanup(config.stop)
        self.client = app.test_client()

    def assert_preflight(self, response, method):
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.headers["Access-Control-Allow-Origin"], ORIGIN)
        self.assertEqual(response.headers["Access-Control-Allow-Methods"], method)
        self.assertEqual(
            {header.lower() for header in response.headers["Access-Control-Allow-Headers"].split(", ")},
            {"content-type", "x-client-id"},
        )
        self.assertTrue({"Origin", "Access-Control-Request-Method", "Access-Control-Request-Headers"}
                        <= set(response.vary))
        self.assertNotIn("Access-Control-Allow-Credentials", response.headers)

    def test_mission_read_and_write_preflight_need_no_client_id_or_database_writes(self):
        self.assert_preflight(preflight(self.client, CURRENT, "GET", headers=" Content-Type, X-CLIENT-ID "), "GET")
        self.assert_preflight(preflight(self.client, NEXT, "POST"), "POST")
        with closing(connect_db(self.database_path)) as db:
            self.assertEqual(db.execute("SELECT COUNT(*) FROM users").fetchone(), (0,))
            self.assertEqual(db.execute("SELECT COUNT(*) FROM missions").fetchone(), (0,))

    def test_actual_requests_keep_mission_responses_and_errors(self):
        client_headers = {"X-Client-Id": "webview-client"}
        webview_headers = {**client_headers, "Origin": ORIGIN, "Content-Type": "application/json"}
        before = self.client.get(CURRENT, headers=client_headers)
        missing = self.client.get(CURRENT, headers=webview_headers)
        self.assertEqual((before.status_code, missing.status_code), (404, 404))
        self.assertEqual(missing.get_json(), before.get_json())
        self.assertEqual(missing.headers["Access-Control-Allow-Origin"], ORIGIN)

        started = self.client.post("/api/v1/collection/sessions", headers=client_headers, json={})
        self.assertEqual(started.status_code, 201)
        plain = self.client.get(CURRENT, headers=client_headers)
        webview = self.client.get(CURRENT, headers=webview_headers)
        self.assertEqual((plain.status_code, webview.status_code), (200, 200))
        self.assertEqual(webview.get_json(), plain.get_json())
        self.assertEqual(webview.headers["Access-Control-Allow-Origin"], ORIGIN)
        self.assertNotIn("Access-Control-Allow-Origin", plain.headers)
        self.assertIn("Origin", plain.vary)

        locked = self.client.post(NEXT, headers=webview_headers, json={})
        self.assertEqual(locked.status_code, 409)
        self.assertEqual(locked.headers["Access-Control-Allow-Origin"], ORIGIN)

    def test_other_origins_do_not_receive_permission(self):
        for origin in ("null", "https://appassets.androidplatform.net", ORIGIN + ".example.test"):
            with self.subTest(origin=origin):
                response = preflight(self.client, CURRENT, "GET", origin=origin)
                self.assertNotIn("Access-Control-Allow-Origin", response.headers)
                self.assertIn("Origin", response.vary)
                actual = self.client.get(CURRENT, headers={"Origin": origin})
                self.assertNotIn("Access-Control-Allow-Origin", actual.headers)

    def test_invalid_preflight_method_or_header_does_not_receive_permission(self):
        for method, headers in (("POST", "X-Client-Id"), ("GET", "Authorization, X-Client-Id")):
            with self.subTest(method=method, headers=headers):
                response = preflight(self.client, CURRENT, method, headers=headers)
                self.assertNotIn("Access-Control-Allow-Origin", response.headers)
                self.assertNotIn("Access-Control-Allow-Headers", response.headers)

    def test_cors_does_not_extend_to_native_or_dashboard_routes(self):
        for path, method in (
            ("/api/v1/sensors", "GET"), ("/api/v1/collection/sessions", "POST"),
            ("/health", "GET"), ("/", "GET"), ("/api/dashboard", "GET"),
        ):
            with self.subTest(path=path):
                response = preflight(self.client, path, method)
                self.assertNotIn("Access-Control-Allow-Origin", response.headers)

    def test_game_routes_are_eligible_when_registered_and_missing_routes_stay_missing(self):
        future = Flask(__name__)
        future.after_request(allow_webview_cors)
        client = future.test_client()
        unregistered = preflight(client, "/api/v1/game/state", "GET")
        self.assertEqual(unregistered.status_code, 404)
        self.assertNotIn("Access-Control-Allow-Origin", unregistered.headers)

        future = Flask(__name__)
        future.after_request(allow_webview_cors)
        paths = {
            "/api/v1/game/state": "GET",
            "/api/v1/game/water": "POST",
            "/api/v1/game/nutrients": "POST",
        }
        for path, method in paths.items():
            future.add_url_rule(path, endpoint=path, view_func=lambda: {"probe": True}, methods=[method])
        client = future.test_client()
        for path, method in paths.items():
            with self.subTest(path=path):
                self.assert_preflight(preflight(client, path, method), method)
                response = client.open(path, method=method, headers={"Origin": ORIGIN})
                self.assertEqual(response.get_json(), {"probe": True})
                self.assertEqual(response.headers["Access-Control-Allow-Origin"], ORIGIN)
