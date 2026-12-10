from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from datetime import UTC, datetime
from io import BytesIO
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Barrier, Event
import unittest
from unittest.mock import patch
from urllib.error import URLError

from app import app, connect_db, init_db


OLD_TIME = "Mon Nov 30 15:10:00 2026"
NEW_TIME = "Mon Nov 30 15:20:00 2026"


class SensorListTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.database_path = Path(directory.name) / "sensors.db"
        init_db(self.database_path)
        config = patch.dict(app.config, {"DATABASE_PATH": self.database_path})
        config.start()
        self.addCleanup(config.stop)
        upstream = patch("routes_collection.urlopen")
        self.urlopen = upstream.start()
        self.addCleanup(upstream.stop)
        self.client = app.test_client()

    def row(self, sensor, latitude=36.6, longitude=127.4, *, timestamp=NEW_TIME, mode="direct"):
        return {
            "sensor": sensor,
            "latitude": latitude,
            "longitude": longitude,
            "temperature": 23,
            "co2": 710,
            "time": timestamp,
            "fresh": False,
            "mode": mode,
        }

    def respond(self, rows):
        self.urlopen.return_value = BytesIO(json.dumps(rows).encode("utf-8"))

    def get_sensors(self):
        return self.client.get("/api/v1/sensors", headers={"X-Client-Id": "test-client"})

    def stored_sensors(self):
        with closing(connect_db(self.database_path, existing_only=True)) as db:
            return db.execute(
                "SELECT sensor_id, mac, lat, lon, enabled FROM sensors ORDER BY sensor_id"
            ).fetchall()

    def test_uses_public_map_and_returns_the_documented_response(self):
        self.respond([self.row("sensor 18")])
        response = self.get_sensors()
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.get_json(), {
            "status": "OK",
            "message": "성공",
            "data": {"sensors": [{"sensorId": "sensor 18", "lat": 36.6, "lon": 127.4, "enabled": True}]},
        })
        upstream_request = self.urlopen.call_args.args[0]
        self.assertEqual(upstream_request.full_url, "http://203.255.81.72:10021/sensor/api/map")
        self.assertEqual(upstream_request.get_method(), "GET")
        self.assertIsNone(upstream_request.data)
        self.assertNotIn("x-client-id", {key.lower() for key, _ in upstream_request.header_items()})
        self.assertEqual(self.stored_sensors(), [("sensor 18", None, 36.6, 127.4, 1)])

    def test_requires_client_id_before_accessing_the_public_map(self):
        for headers in ({}, {"X-Client-Id": "   "}):
            response = self.client.get("/api/v1/sensors", headers=headers)
            self.assertEqual(response.status_code, 400)
            self.assertEqual(set(response.get_json()), {"status", "message", "data"})
            self.assertIsNone(response.get_json()["data"])
        self.urlopen.assert_not_called()

    def test_normalizes_names_and_uses_newest_timestamp_across_direct_and_mobile(self):
        self.respond([
            self.row("OpenSrc1", 36.65, mode="mobile"),
            {**self.row("SENSOR 7", 36.61, timestamp=OLD_TIME), "fresh": True},
            self.row("sensor 07", 36.65),
            self.row("opensrc2"), self.row("opensrc3"), self.row("opensrc4"), self.row("opensrc5"),
            self.row("sensor 35"), self.row("unregistered"),
            self.row("sensor 08", timestamp="invalid date"),
            self.row("sensor 09", mode="unknown"),
        ])
        response = self.get_sensors()
        self.assertEqual(response.status_code, 200)
        sensors = response.get_json()["data"]["sensors"]
        self.assertEqual([s["sensorId"] for s in sensors],
                         ["sensor 07", "sensor 15", "sensor 31", "sensor 32", "sensor 33"])
        self.assertEqual(sensors[0]["lat"], 36.65)

    def test_invalid_coordinates_and_conflicting_latest_rows_are_kept_without_coordinates(self):
        self.respond([
            self.row("sensor 01", 91),
            self.row("sensor 02", 36.6, None),
            self.row("sensor 03", True),
            self.row("sensor 04", 36.61),
            self.row("sensor 04", 36.62, mode="mobile"),
            self.row("sensor 04", 36.63, timestamp=OLD_TIME),
            self.row("sensor 05", 36.6, float("inf")),
            self.row("sensor 06", 36.6, "127.4"),
            self.row("sensor 07", 36.6, 180.01),
        ])
        response = self.get_sensors()
        self.assertEqual(response.status_code, 200)
        sensors = response.get_json()["data"]["sensors"]
        self.assertEqual(len(sensors), 7)
        self.assertTrue(all(s["lat"] is None and s["lon"] is None for s in sensors))

    def test_refresh_updates_coordinates_and_preserves_mac_enabled_and_absent_registrations(self):
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("INSERT INTO sensors (sensor_id, mac, lat, lon, enabled) VALUES ('sensor 07', 'fixture-mac', 1, 2, 0)")
            db.execute("INSERT INTO sensors (sensor_id, lat, lon, enabled) VALUES ('sensor 34', 3, 4, 1)")
        self.respond([self.row("opensrc1")])
        response = self.get_sensors()
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.get_json()["data"]["sensors"][0]["enabled"], False)
        self.assertEqual(self.stored_sensors(), [
            ("sensor 07", "fixture-mac", 36.6, 127.4, 0),
            ("sensor 34", None, 3.0, 4.0, 1),
        ])

    def test_map_timestamp_is_persisted_and_only_a_strictly_newer_response_can_replace_it(self):
        cases = [
            (OLD_TIME, 36.60, 36.60),
            (NEW_TIME, 36.61, 36.61),
            (OLD_TIME, 36.62, 36.61),
            (NEW_TIME, 36.63, 36.61),
        ]
        for timestamp, offered, expected in cases:
            with self.subTest(timestamp=timestamp, offered=offered):
                self.respond([self.row("sensor 18", offered, timestamp=timestamp)])
                reply = self.get_sensors()
                self.assertEqual(reply.status_code, 200)
                self.assertEqual(reply.get_json()["data"]["sensors"][0]["lat"], expected)

        with closing(connect_db(self.database_path)) as db:
            self.assertEqual(db.execute(
                "SELECT lat, map_observed_at FROM sensors WHERE sensor_id = 'sensor 18'"
            ).fetchone(), (36.61, "2026-11-30T06:20:00Z"))

    def test_slower_older_public_response_cannot_overwrite_a_newer_coordinate(self):
        older_fetch_in_progress = Event()
        finish_older_fetch = Event()

        def fetch(*_args, **_options):
            if not older_fetch_in_progress.is_set():
                older_fetch_in_progress.set()
                if not finish_older_fetch.wait(5):
                    raise TimeoutError("test did not release older fetch")
                row = self.row("sensor 18", 36.60, timestamp=OLD_TIME)
            else:
                row = self.row("sensor 18", 36.61, timestamp=NEW_TIME)
            return BytesIO(json.dumps([row]).encode("utf-8"))

        def get(client_id):
            return app.test_client().get("/api/v1/sensors", headers={"X-Client-Id": client_id})

        self.urlopen.side_effect = fetch
        with ThreadPoolExecutor(max_workers=2) as pool:
            older = pool.submit(get, "older-fetch")
            try:
                self.assertTrue(older_fetch_in_progress.wait(5))
                newer_response = pool.submit(get, "newer-fetch").result(timeout=5)
                self.assertEqual(newer_response.status_code, 200)
            finally:
                finish_older_fetch.set()
            older_response = older.result(timeout=5)

        self.assertEqual(older_response.status_code, 200)
        self.assertEqual(older_response.get_json(), newer_response.get_json())
        self.assertEqual(self.stored_sensors(), [("sensor 18", None, 36.61, 127.4, 1)])

    def test_upstream_errors_leave_existing_registrations_untouched(self):
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("INSERT INTO sensors (sensor_id, lat, lon, enabled) VALUES ('sensor 07', 1, 2, 1)")
        self.urlopen.side_effect = URLError("offline")
        with self.assertLogs(app.logger):
            response = self.get_sensors()
        self.assertEqual(response.status_code, 503)
        self.assertEqual(response.get_json()["status"], "ERROR")
        self.assertIsNone(response.get_json()["data"])

        self.urlopen.side_effect = None
        for data in [b"not JSON", b"{}", b"[{}]"]:
            with self.subTest(data=data):
                self.urlopen.return_value = BytesIO(data)
                with self.assertLogs(app.logger):
                    response = self.get_sensors()
                self.assertEqual(response.status_code, 503)
                self.assertIsNone(response.get_json()["data"])
        self.assertEqual(self.stored_sensors(), [("sensor 07", None, 1.0, 2.0, 1)])

    def test_database_write_failure_rolls_back_the_entire_map_update(self):
        with closing(connect_db(self.database_path)) as db, db:
            db.executescript(
                """CREATE TRIGGER fail_on_sensor_02 BEFORE INSERT ON sensors
                   WHEN NEW.sensor_id = 'sensor 02'
                   BEGIN SELECT RAISE(ABORT, 'simulated write failure'); END;"""
            )
        self.respond([self.row("sensor 01"), self.row("sensor 02")])
        with self.assertLogs(app.logger):
            response = self.get_sensors()
        self.assertEqual(response.status_code, 503)
        self.assertEqual(self.stored_sensors(), [])


class CollectionSessionTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.database_path = Path(directory.name) / "sessions.db"
        init_db(self.database_path)
        config = patch.dict(app.config, {"DATABASE_PATH": self.database_path})
        config.start()
        self.addCleanup(config.stop)

    def start_session(self, client_id):
        return app.test_client().post(
            "/api/v1/collection/sessions",
            headers={"X-Client-Id": client_id},
            json={},
        )

    def rows(self, query):
        with closing(connect_db(self.database_path, existing_only=True)) as db:
            return db.execute(query).fetchall()

    def test_registers_user_and_persists_an_active_session(self):
        response = self.start_session("client-a")
        self.assertEqual(response.status_code, 201)
        payload = response.get_json()
        session_id = payload["data"]["sessionId"]
        self.assertTrue(session_id)
        self.assertEqual(payload, {
            "status": "OK",
            "message": "성공",
            "data": {"sessionId": session_id, "state": "collecting"},
        })
        self.assertEqual(self.rows("SELECT client_id FROM users"), [("client-a",)])
        stored_id, client_id, state, started_at, closed_at = self.rows(
            "SELECT session_id, client_id, state, started_at, closed_at FROM collection_sessions"
        )[0]
        self.assertEqual((stored_id, client_id, state, closed_at),
                         (session_id, "client-a", "collecting", None))
        self.assertEqual(datetime.fromisoformat(started_at).tzinfo, UTC)
        self.assertEqual(self.rows("SELECT client_id, growth, stage FROM game_states"),
                         [("client-a", 0, "sprout")])
        self.assertEqual(self.rows("SELECT grade, quantity FROM nutrient_inventory ORDER BY grade"),
                         [("advanced", 0), ("basic", 0), ("premium", 0)])
        self.assertEqual(self.rows("SELECT client_id, state FROM missions"),
                         [("client-a", "collecting")])

    def test_duplicate_active_session_is_a_conflict_and_other_users_are_independent(self):
        first = self.start_session("client-a")
        duplicate = self.start_session("client-a")
        other = self.start_session("client-b")

        self.assertEqual(first.status_code, 201)
        self.assertEqual(duplicate.status_code, 409)
        self.assertEqual(duplicate.get_json(), {
            "status": "ERROR", "message": "이미 수집 중인 세션이 있습니다.", "data": None,
        })
        self.assertEqual(other.status_code, 201)
        self.assertEqual(self.rows(
            "SELECT client_id, session_id FROM collection_sessions ORDER BY client_id"
        ), [
            ("client-a", first.get_json()["data"]["sessionId"]),
            ("client-b", other.get_json()["data"]["sessionId"]),
        ])

    def test_existing_user_can_start_after_previous_session_is_closed(self):
        first = self.start_session("client-a")
        self.assertEqual(first.status_code, 201)
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("UPDATE collection_sessions SET state = 'closed', closed_at = started_at")

        second = self.start_session("client-a")
        self.assertEqual(second.status_code, 201)
        self.assertNotEqual(first.get_json()["data"]["sessionId"], second.get_json()["data"]["sessionId"])
        self.assertEqual(self.rows("SELECT state FROM collection_sessions ORDER BY state"),
                         [("closed",), ("collecting",)])
        self.assertEqual(self.rows("SELECT COUNT(*) FROM users"), [(1,)])

    def test_bad_requests_return_400_without_creating_rows(self):
        client = app.test_client()
        headers = {"X-Client-Id": "client-a"}
        requests = [
            {"json": {}},
            {"headers": {"X-Client-Id": "   "}, "json": {}},
            {"headers": headers},
            {"headers": headers, "data": "{}", "content_type": "text/plain"},
            {"headers": headers, "data": "{", "content_type": "application/json"},
            {"headers": headers, "data": "null", "content_type": "application/json"},
            {"headers": headers, "json": []},
            {"headers": headers, "json": {"clientId": "other-user"}},
        ]
        for options in requests:
            with self.subTest(options=options):
                response = client.post("/api/v1/collection/sessions", **options)
                self.assertEqual(response.status_code, 400)
                self.assertEqual(set(response.get_json()), {"status", "message", "data"})
                self.assertEqual(response.get_json()["status"], "ERROR")
                self.assertIsNone(response.get_json()["data"])
        self.assertEqual(self.rows("SELECT COUNT(*) FROM users"), [(0,)])
        self.assertEqual(self.rows("SELECT COUNT(*) FROM collection_sessions"), [(0,)])

    def test_session_write_failure_rolls_back_user_registration(self):
        with closing(connect_db(self.database_path)) as db, db:
            db.executescript(
                """CREATE TRIGGER fail_session_insert BEFORE INSERT ON collection_sessions
                   BEGIN SELECT RAISE(ABORT, 'simulated write failure'); END;"""
            )
        with self.assertLogs(app.logger):
            response = self.start_session("client-a")
        self.assertEqual(response.status_code, 503)
        self.assertIsNone(response.get_json()["data"])
        self.assertEqual(self.rows("SELECT COUNT(*) FROM users"), [(0,)])
        self.assertEqual(self.rows("SELECT COUNT(*) FROM collection_sessions"), [(0,)])

    def test_simultaneous_requests_create_only_one_session(self):
        start = Barrier(2, timeout=5)

        def request_session():
            start.wait()
            return self.start_session("client-a").status_code

        with ThreadPoolExecutor(max_workers=2) as executor:
            requests = [executor.submit(request_session) for _ in range(2)]
            statuses = sorted(result.result(timeout=10) for result in requests)
        self.assertEqual(statuses, [201, 409])
        self.assertEqual(self.rows("SELECT COUNT(*) FROM collection_sessions"), [(1,)])
        self.assertEqual(self.rows("SELECT COUNT(*) FROM users"), [(1,)])
