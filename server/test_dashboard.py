from base64 import b64encode
from contextlib import closing
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from app import app, connect_db, init_db


NOW = "2026-12-07T06:00:00Z"
ADMIN_USER = "dashboard-admin"
ADMIN_PASSWORD = "별도-관리-계정"
OWNER = "private-client-identifier"
OTHER = "another-private-client"
SENSORS = [f"sensor {index:02d}" for index in range(1, 7)]


def authorization(username=ADMIN_USER, password=ADMIN_PASSWORD):
    credentials = b64encode(f"{username}:{password}".encode("utf-8")).decode("ascii")
    return {"Authorization": f"Basic {credentials}"}


class DashboardTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.database_path = Path(directory.name) / "dashboard.db"
        init_db(self.database_path)
        config = patch.dict(app.config, {"DATABASE_PATH": self.database_path})
        config.start()
        self.addCleanup(config.stop)
        auth = patch.dict("os.environ", {
            "DASHBOARD_USERNAME": ADMIN_USER, "DASHBOARD_PASSWORD": ADMIN_PASSWORD,
        })
        auth.start()
        self.addCleanup(auth.stop)
        self.client = app.test_client()
        self.auth = authorization()

    def data(self, query=""):
        return self.client.get("/api/dashboard" + query, headers=self.auth)

    def test_page_and_api_require_valid_credentials_only_on_dashboard_routes(self):
        for path in ("/", "/api/dashboard"):
            for headers in ({}, authorization(password="wrong"), authorization(username="wrong")):
                with self.subTest(path=path, headers=headers):
                    result = self.client.get(path, headers=headers)
                    self.assertEqual(result.status_code, 401)
                    self.assertTrue(result.headers["WWW-Authenticate"].startswith("Basic "))
                    self.assertEqual(result.headers["Cache-Control"], "no-store")
        self.assertEqual(self.client.get("/health").status_code, 200)
        mission = self.client.get("/api/v1/mission/current", headers={"X-Client-Id": "test"})
        self.assertEqual(mission.status_code, 404)

    def test_dashboard_is_disabled_if_either_credential_is_unconfigured(self):
        for variable in ("DASHBOARD_USERNAME", "DASHBOARD_PASSWORD"):
            with self.subTest(variable=variable), patch.dict("os.environ", {variable: ""}):
                self.assertEqual(self.client.get("/", headers=self.auth).status_code, 503)
                self.assertEqual(self.data().status_code, 503)

    def test_page_loads_local_assets_and_has_each_rendered_anchor(self):
        response = self.client.get("/", headers=self.auth)
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.headers["Cache-Control"], "no-store")
        self.assertIn("frame-ancestors 'none'", response.headers["Content-Security-Policy"])
        markup = response.get_data(as_text=True)
        for expected in ('lang="ko"', "캠퍼스 새싹 지킴이", 'data-api="/api/dashboard"', "5초마다 자동 갱신"):
            self.assertIn(expected, markup)
        for section in ("measurements", "missions", "users", "batches"):
            self.assertIn(f'href="#{section}"', markup)
            self.assertIn(f'id="{section}"', markup)
        for asset in ("/static/dashboard.css", "/static/dashboard.js"):
            self.assertIn(asset, markup)
            with self.client.get(asset) as served_asset:
                self.assertEqual(served_asset.status_code, 200)

    def test_empty_database_has_zero_counts_and_empty_pages(self):
        response = self.data()
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.headers["Cache-Control"], "no-store")
        data = response.get_json()
        self.assertEqual((data["server"], data["database"]), ("ok", "ok"))
        self.assertEqual(data["counts"], {
            "sensors": 0, "active_sensors": 0, "users": 0, "sessions": 0,
            "measurements": 0, "completed_missions": 0,
        })
        self.assertEqual(data["measurements"], [])
        for section in ("missions", "users", "batches"):
            self.assertEqual(data[section], {"items": [], "page": 1, "pages": 1, "total": 0})

    def seed_records(self):
        with closing(connect_db(self.database_path)) as db, db:
            db.executemany("INSERT INTO users (client_id) VALUES (?)", [(OWNER,), (OTHER,)])
            db.executemany(
                "INSERT INTO sensors (sensor_id, lat, lon, enabled) VALUES (?, 36.6, 127.4, ?)",
                [(sensor, int(index < 5)) for index, sensor in enumerate(SENSORS)],
            )
            db.executemany(
                """INSERT INTO collection_sessions (session_id, client_id, state, started_at)
                   VALUES (?, ?, 'collecting', ?)""",
                [("session-a", OWNER, NOW), ("session-b", OTHER, NOW)],
            )
            db.execute(
                """INSERT INTO measurement_batches
                   (session_id, batch_id, accepted, rejected, request_hash, response_json)
                   VALUES ('session-a', ?, 31, 2, 'fixture', '{}')""",
                (OWNER + "-batch",),
            )
            db.executemany(
                """INSERT INTO measurements
                   (session_id, batch_id, sensor_id, measured_at, temperature_c, co2_ppm, rssi)
                   VALUES ('session-a', ?, 'sensor 01', ?, 24.5, 720, ?)""",
                [(OWNER + "-batch", f"2026-12-07T06:00:{i:02d}Z", -60 if i < 30 else None)
                 for i in range(31)],
            )
            db.executemany(
                "INSERT INTO missions (mission_id, client_id, state, started_at) VALUES (?, ?, 'collecting', ?)",
                [("mission-done", OWNER, NOW), ("mission-pending", OTHER, NOW)],
            )
            selected = [SENSORS[2], SENSORS[0], SENSORS[1], SENSORS[4], SENSORS[3]]
            db.executemany(
                """INSERT INTO mission_sensors (mission_id, sensor_id, accepted_order, accepted_at, selected)
                   VALUES ('mission-done', ?, ?, ?, ?)""",
                [(sensor, position, NOW, int(sensor in selected))
                 for position, sensor in enumerate(selected + [SENSORS[5]], 1)],
            )
            db.execute(
                """UPDATE missions SET state = 'completed', average_distance_m = 75.5, completed_at = ?
                   WHERE mission_id = 'mission-done'""",
                (NOW,),
            )
            db.execute("INSERT INTO rewards VALUES ('mission-done', 'advanced', 1, ?)", (NOW,))
            db.execute(
                """INSERT INTO game_states (client_id, growth, stage, temperature_state, co2_state)
                   VALUES (?, 42, 'growing', 'normal', 'high')""",
                (OWNER,),
            )
            db.executemany(
                "INSERT INTO nutrient_inventory (client_id, grade, quantity) VALUES (?, ?, ?)",
                [(OWNER, "basic", 0), (OWNER, "advanced", 3), (OWNER, "premium", 1)],
            )
        return selected

    def test_snapshot_uses_real_rows_masks_identifiers_and_does_not_mutate_db(self):
        selected = self.seed_records()
        with closing(connect_db(self.database_path)) as db:
            original = list(db.iterdump())
        response = self.data()
        self.assertEqual(response.status_code, 200)
        data = response.get_json()
        self.assertEqual(data["counts"], {
            "sensors": 6, "active_sensors": 5, "users": 2, "sessions": 2,
            "measurements": 31, "completed_missions": 1,
        })
        self.assertEqual(len(data["measurements"]), 30)
        self.assertEqual(data["measurements"][0], {
            "sensor_id": "sensor 01", "measured_at": "2026-12-07T06:00:30Z",
            "temperature_c": 24.5, "co2_ppm": 720, "rssi": None,
        })
        self.assertEqual(data["measurements"][-1]["measured_at"], "2026-12-07T06:00:01Z")
        done = next(mission for mission in data["missions"]["items"] if mission["state"] == "completed")
        pending = next(mission for mission in data["missions"]["items"] if mission["state"] == "collecting")
        self.assertEqual((done["sensor_count"], done["selected_sensors"], done["average_distance_m"], done["reward_grade"]),
                         (6, selected, 75.5, "advanced"))
        self.assertEqual((pending["sensor_count"], pending["selected_sensors"], pending["reward_grade"]), (0, [], None))
        user = next(user for user in data["users"]["items"] if user["user"] == done["user"])
        self.assertRegex(user["user"], r"^U-[0-9a-f]{12}$")
        self.assertEqual((user["growth"], user["stage"], user["temperature_state"], user["co2_state"]),
                         (42, "growing", "normal", "high"))
        self.assertEqual((user["basic"], user["advanced"], user["premium"]), (0, 3, 1))
        self.assertTrue(any(row["growth"] is None and row["basic"] is None for row in data["users"]["items"]))
        batch = data["batches"]["items"][0]
        self.assertEqual((batch["user"], batch["accepted"], batch["rejected"]), (user["user"], 31, 2))
        self.assertRegex(batch["batch"], r"^B-[0-9a-f]{12}$")
        for private in (OWNER, OTHER, "client_id", ADMIN_PASSWORD, "request_hash"):
            self.assertNotIn(private, response.get_data(as_text=True))

        self.assertEqual(self.data().get_json(), data)
        for path in ("/", "/api/dashboard"):
            self.assertEqual(self.client.post(path, headers=self.auth, json={}).status_code, 405)
        with closing(connect_db(self.database_path)) as db:
            self.assertEqual(list(db.iterdump()), original)

    def test_pagination_returns_remaining_users_and_clamps_invalid_pages(self):
        with closing(connect_db(self.database_path)) as db, db:
            db.executemany("INSERT INTO users VALUES (?)", [(f"client-{index:02d}",) for index in range(32)])
        first = self.data("?users=not-a-number").get_json()["users"]
        last = self.data("?users=999").get_json()["users"]
        self.assertEqual((first["page"], first["pages"], first["total"], len(first["items"])), (1, 2, 32, 30))
        self.assertEqual((last["page"], len(last["items"])), (2, 2))
        self.assertFalse({row["user"] for row in first["items"]} & {row["user"] for row in last["items"]})

    def test_database_failure_reports_status_without_creating_a_database(self):
        missing = self.database_path.with_name("missing.db")
        with patch.dict(app.config, {"DATABASE_PATH": missing}), self.assertLogs(app.logger):
            failure = self.data()
            self.assertEqual(self.client.get("/", headers=self.auth).status_code, 200)
        self.assertEqual(failure.status_code, 503)
        self.assertEqual(failure.get_json(), {
            "server": "ok", "database": "error", "error": "데이터베이스를 조회할 수 없습니다.",
        })
        self.assertFalse(missing.exists())
