from contextlib import closing
from pathlib import Path
from tempfile import TemporaryDirectory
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

    def test_state_shows_water_unavailable_after_today_and_no_unknown_user_creation(self):
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("UPDATE game_states SET last_water_date = ? WHERE client_id = 'client-a'", (TODAY,))
        with patch("routes_game.korean_today", return_value=TODAY):
            response = self.client.get("/api/v1/game/state", headers={"X-Client-Id": "client-a"})
        self.assertFalse(response.get_json()["data"]["waterAvailable"])
        missing = self.client.get("/api/v1/game/state", headers={"X-Client-Id": "unknown"})
        self.assertEqual(missing.status_code, 404)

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
