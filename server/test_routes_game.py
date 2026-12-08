from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Barrier
import unittest
from unittest.mock import patch

from app import app, connect_db, init_db


TODAY = "2026-11-30"


class GameRoutesTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.database_path = Path(directory.name) / "game.db"
        init_db(self.database_path)
        config = patch.dict(app.config, {"DATABASE_PATH": self.database_path})
        config.start()
        self.addCleanup(config.stop)
        self.client = app.test_client()
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("INSERT INTO users VALUES ('client-a')")
            db.execute("INSERT INTO users VALUES ('client-b')")
            db.execute(
                """INSERT INTO game_states (client_id, growth, stage, temperature_state, co2_state)
                   VALUES ('client-a', 29, 'sprout', 'normal', 'high')"""
            )
            db.execute("INSERT INTO nutrient_inventory VALUES ('client-a', 'basic', 1)")
            db.execute("INSERT INTO nutrient_inventory VALUES ('client-a', 'advanced', 0)")
            db.execute("INSERT INTO nutrient_inventory VALUES ('client-a', 'premium', 0)")

    def post(self, endpoint, body, client_id="client-a"):
        return self.client.post(endpoint, headers={"X-Client-Id": client_id}, json=body)

    def rows(self, query, parameters=()):
        with closing(connect_db(self.database_path, existing_only=True)) as db:
            return db.execute(query, parameters).fetchall()

    def test_state_returns_exact_environment_and_inventory_fields(self):
        with patch("routes_game.korean_today", return_value=TODAY):
            response = self.client.get("/api/v1/game/state", headers={"X-Client-Id": "client-a"})
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.get_json(), {
            "status": "OK", "message": "성공", "data": {
                "growth": 29, "stage": "sprout",
                "environment": {"temperature": "normal", "co2": "high"},
                "nutrients": {"basic": 1, "advanced": 0, "premium": 0},
                "waterAvailable": True,
            },
        })

    def test_state_shows_water_unavailable_after_today(self):
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("UPDATE game_states SET last_water_date = ? WHERE client_id = 'client-a'", (TODAY,))
        with patch("routes_game.korean_today", return_value=TODAY):
            response = self.client.get("/api/v1/game/state", headers={"X-Client-Id": "client-a"})
        self.assertFalse(response.get_json()["data"]["waterAvailable"])

    def test_first_home_read_initializes_game_state_without_a_session_or_mission(self):
        origin = "http://appassets.androidplatform.net"
        preflight = self.client.options("/api/v1/game/state", headers={
            "Origin": origin,
            "Access-Control-Request-Method": "GET",
            "Access-Control-Request-Headers": "content-type, x-client-id",
        })
        self.assertEqual(preflight.status_code, 200)
        self.assertEqual(preflight.headers["Access-Control-Allow-Origin"], origin)
        self.assertEqual(self.rows("SELECT client_id FROM users ORDER BY client_id"), [("client-a",), ("client-b",)])

        headers = {"X-Client-Id": "new-home", "Origin": origin}
        initial = self.client.get("/api/v1/game/state", headers=headers)
        self.assertEqual(initial.status_code, 200)
        self.assertEqual(initial.headers["Access-Control-Allow-Origin"], origin)
        self.assertEqual(initial.get_json(), {
            "status": "OK", "message": "성공", "data": {
                "growth": 0, "stage": "sprout",
                "environment": {"temperature": "normal", "co2": "normal"},
                "nutrients": {"basic": 0, "advanced": 0, "premium": 0},
                "waterAvailable": True,
            },
        })
        self.assertEqual(self.rows("SELECT * FROM collection_sessions"), [])
        self.assertEqual(self.rows("SELECT * FROM missions"), [])
        self.assertEqual(self.client.get("/api/v1/game/state", headers=headers).get_json(), initial.get_json())

        with patch("game_state.korean_today", return_value=TODAY), patch("routes_game.korean_today", return_value=TODAY):
            self.assertEqual(self.post("/api/v1/game/water", {}, "new-home").status_code, 200)
            started = self.post("/api/v1/collection/sessions", {}, "new-home")
            self.assertEqual(started.status_code, 201)
            state = self.client.get("/api/v1/game/state", headers=headers).get_json()["data"]
            self.assertEqual((state["growth"], state["waterAvailable"]), (1, False))
        self.assertEqual(self.rows("SELECT client_id, state FROM missions"), [("new-home", "collecting")])

    def test_first_state_read_preserves_existing_inventory_when_profile_is_missing(self):
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("INSERT INTO nutrient_inventory VALUES ('client-b', 'premium', 2)")

        response = self.client.get("/api/v1/game/state", headers={"X-Client-Id": "client-b"})
        self.assertEqual(response.status_code, 200)
        data = response.get_json()["data"]
        self.assertEqual((data["growth"], data["nutrients"]), (0, {"basic": 0, "advanced": 0, "premium": 2}))
        self.assertEqual(self.rows("SELECT growth FROM game_states WHERE client_id = 'client-a'"), [(29,)])

    def test_first_home_reads_and_collection_start_can_run_concurrently(self):
        ready = Barrier(3, timeout=5)

        def request_game_or_collection(method, path):
            ready.wait()
            options = {"json": {}} if method == "POST" else {}
            return app.test_client().open(
                path, method=method, headers={"X-Client-Id": "concurrent-user"}, **options,
            ).status_code

        with ThreadPoolExecutor(max_workers=3) as executor:
            home = [executor.submit(request_game_or_collection, "GET", "/api/v1/game/state") for _ in range(2)]
            collect = executor.submit(request_game_or_collection, "POST", "/api/v1/collection/sessions")
            self.assertEqual([request.result(timeout=8) for request in home], [200, 200])
            self.assertEqual(collect.result(timeout=8), 201)
        self.assertEqual(self.rows("SELECT growth FROM game_states WHERE client_id = 'concurrent-user'"), [(0,)])
        self.assertEqual(self.rows("SELECT COUNT(*) FROM nutrient_inventory WHERE client_id = 'concurrent-user'"), [(3,)])
        self.assertEqual(self.rows("SELECT COUNT(*) FROM missions WHERE client_id = 'concurrent-user'"), [(1,)])

    def test_first_home_initialization_rolls_back_when_inventory_cannot_be_written(self):
        with closing(connect_db(self.database_path)) as db, db:
            db.execute(
                """CREATE TRIGGER fail_first_inventory BEFORE INSERT ON nutrient_inventory
                   WHEN NEW.client_id = 'new-home'
                   BEGIN SELECT RAISE(ABORT, 'test failure'); END"""
            )
        with self.assertLogs(app.logger):
            response = self.client.get("/api/v1/game/state", headers={"X-Client-Id": "new-home"})
        self.assertEqual(response.status_code, 503)
        self.assertEqual(self.rows("SELECT client_id FROM users WHERE client_id = 'new-home'"), [])
        self.assertEqual(self.rows("SELECT client_id FROM game_states WHERE client_id = 'new-home'"), [])

    def test_water_success_includes_water_available_false_and_repeat_conflicts(self):
        with patch("game_state.korean_today", return_value=TODAY):
            response = self.post("/api/v1/game/water", {})
            repeated = self.post("/api/v1/game/water", {})
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.get_json()["data"],
                         {"growth": 30, "stage": "growing", "waterAvailable": False})
        self.assertEqual(repeated.status_code, 409)

    def test_water_cannot_cross_79_but_flowering_can_reach_100(self):
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("UPDATE game_states SET growth = 79, stage = 'growing' WHERE client_id = 'client-a'")
        with patch("game_state.korean_today", return_value=TODAY):
            capped = self.post("/api/v1/game/water", {})
        self.assertEqual(capped.get_json()["data"],
                         {"growth": 79, "stage": "growing", "waterAvailable": False})
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("UPDATE game_states SET growth = 99, stage = 'flowering', last_water_date = NULL "
                       "WHERE client_id = 'client-a'")
        with patch("game_state.korean_today", return_value=TODAY):
            flowering = self.post("/api/v1/game/water", {})
        self.assertEqual(flowering.get_json()["data"],
                         {"growth": 100, "stage": "flowering", "waterAvailable": False})

    def test_nutrient_success_has_grade_remaining_and_can_flower(self):
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("UPDATE game_states SET growth = 79, stage = 'growing' WHERE client_id = 'client-a'")
        response = self.post("/api/v1/game/nutrients", {"grade": "basic"})
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.get_json(), {
            "status": "OK", "message": "성공", "data": {
                "growth": 89, "stage": "flowering", "grade": "basic", "remaining": 0,
            },
        })

    def test_nutrient_validation_and_insufficient_inventory(self):
        self.assertEqual(self.post("/api/v1/game/nutrients", {}).status_code, 400)
        self.assertEqual(self.post("/api/v1/game/nutrients", {"grade": "unknown"}).status_code, 400)
        before = self.rows("SELECT growth, stage FROM game_states WHERE client_id = 'client-a'")
        insufficient = self.post("/api/v1/game/nutrients", {"grade": "premium"})
        self.assertEqual(insufficient.status_code, 409)
        self.assertEqual(self.rows("SELECT growth, stage FROM game_states WHERE client_id = 'client-a'"), before)

    def test_route_headers_and_bodies(self):
        self.assertEqual(self.client.get("/api/v1/game/state").status_code, 400)
        self.assertEqual(self.client.post("/api/v1/game/water", json={}).status_code, 400)
        self.assertEqual(self.post("/api/v1/game/water", {"extra": True}).status_code, 400)
        self.assertEqual(self.post("/api/v1/game/nutrients", {"grade": "basic", "extra": 1}).status_code, 400)


if __name__ == "__main__":
    unittest.main()
