from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from datetime import UTC, datetime
from itertools import combinations
from math import fsum, radians
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Barrier
import unittest
from unittest.mock import patch

from app import app, connect_db, init_db


OLDER = "2026-11-29T05:00:00Z"
NOW = "2026-11-30T05:00:00Z"
SENSORS = [f"sensor {number:02d}" for number in range(1, 7)]


class CurrentMissionTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.database_path = Path(directory.name) / "missions.db"
        init_db(self.database_path)
        config = patch.dict(app.config, {"DATABASE_PATH": self.database_path})
        config.start()
        self.addCleanup(config.stop)
        self.client = app.test_client()
        with closing(connect_db(self.database_path)) as db, db:
            db.executemany("INSERT INTO users VALUES (?)", [("client-a",), ("client-b",)])
            db.executemany(
                "INSERT INTO sensors (sensor_id, lat, lon, enabled) VALUES (?, 0, ?, 1)",
                [(sensor, index * 0.0002) for index, sensor in enumerate(SENSORS)],
            )

    def get_mission(self, client_id="client-a"):
        headers = {} if client_id is None else {"X-Client-Id": client_id}
        return self.client.get("/api/v1/mission/current", headers=headers)

    def rows(self, query):
        with closing(connect_db(self.database_path, existing_only=True)) as db:
            return db.execute(query).fetchall()

    def start(self, mission_id, client_id="client-a", started_at=NOW, sensors=()):
        with closing(connect_db(self.database_path)) as db, db:
            db.execute(
                """INSERT INTO missions (mission_id, client_id, state, started_at)
                   VALUES (?, ?, 'collecting', ?)""",
                (mission_id, client_id, started_at),
            )
            db.executemany(
                """INSERT INTO mission_sensors (mission_id, sensor_id, accepted_order, accepted_at)
                   VALUES (?, ?, ?, ?)""",
                [(mission_id, sensor, order, started_at) for order, sensor in enumerate(sensors, 1)],
            )

    def finish(self, mission_id, sensors, grant_reward=True):
        with closing(connect_db(self.database_path)) as db, db:
            db.executemany(
                "UPDATE mission_sensors SET selected = 1 WHERE mission_id = ? AND sensor_id = ?",
                [(mission_id, sensor_id) for sensor_id in sensors],
            )
            db.execute(
                """UPDATE missions SET state = 'completed', average_distance_m = 85, completed_at = ?
                   WHERE mission_id = ?""",
                (NOW, mission_id),
            )
            if grant_reward:
                db.execute("INSERT INTO rewards VALUES (?, 'advanced', 1, ?)", (mission_id, NOW))

    def assert_api_error(self, response, status):
        self.assertEqual(response.status_code, status)
        payload = response.get_json()
        self.assertEqual(set(payload), {"status", "message", "data"})
        self.assertEqual(payload["status"], "ERROR")
        self.assertIsNone(payload["data"])

    def test_collecting_returns_all_candidates_in_accepted_order_and_isolates_users(self):
        order = list(reversed(SENSORS))
        self.start("m-a", sensors=order)
        self.start("m-b", client_id="client-b", sensors=SENSORS[:2])

        response = self.get_mission()
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.get_json(), {
            "status": "OK", "message": "성공", "data": {
                "missionId": "m-a", "sensorIds": order, "distinctCount": 6, "goal": 5,
                "state": "collecting", "averageDistanceMeters": None, "reward": None,
            },
        })
        other = self.get_mission("client-b").get_json()["data"]
        self.assertEqual((other["missionId"], other["sensorIds"]), ("m-b", SENSORS[:2]))

    def test_completed_returns_only_selected_sensors_and_stored_reward_without_writes(self):
        order = list(reversed(SENSORS))
        self.start("m-a", sensors=order)
        chosen = order[1:]
        self.finish("m-a", chosen)
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("INSERT INTO nutrient_inventory VALUES ('client-a', 'advanced', 3)")
            db.execute("UPDATE sensors SET lat = NULL WHERE sensor_id = ?", (chosen[0],))
        queries = [
            "SELECT * FROM missions", "SELECT * FROM mission_sensors ORDER BY accepted_order",
            "SELECT * FROM rewards", "SELECT * FROM nutrient_inventory",
        ]
        before = [self.rows(query) for query in queries]

        for _ in range(2):
            response = self.get_mission()
            self.assertEqual(response.status_code, 200)
            self.assertEqual(response.get_json(), {
                "status": "OK", "message": "성공", "data": {
                    "missionId": "m-a", "sensorIds": chosen, "distinctCount": 5, "goal": 5,
                    "state": "completed", "averageDistanceMeters": 85.0,
                    "reward": {"grade": "advanced", "quantity": 1},
                },
            })
        self.assertEqual([self.rows(query) for query in queries], before)

    def test_current_prefers_collecting_then_most_recently_started_completed_mission(self):
        self.start("older", started_at=OLDER, sensors=SENSORS[:5])
        self.finish("older", SENSORS[:5])
        self.start("newer", sensors=SENSORS[:5])
        self.finish("newer", SENSORS[:5])
        self.assertEqual(self.get_mission().get_json()["data"]["missionId"], "newer")

        # Even with an earlier timestamp, an active mission is preferred over history.
        self.start("active", started_at=OLDER)
        response = self.get_mission()
        self.assertEqual(response.status_code, 200)
        data = response.get_json()["data"]
        self.assertEqual((data["missionId"], data["sensorIds"], data["distinctCount"]), ("active", [], 0))

    def test_mission_not_found_does_not_create_users_missions_or_rewards(self):
        self.start("m-b", client_id="client-b", sensors=SENSORS[:2])
        self.assert_api_error(self.get_mission(), 404)
        self.assert_api_error(self.get_mission("unknown"), 404)
        self.assertEqual(self.rows("SELECT client_id FROM users ORDER BY client_id"),
                         [("client-a",), ("client-b",)])
        self.assertEqual(self.rows("SELECT mission_id FROM missions"), [("m-b",)])
        self.assertEqual(self.rows("SELECT * FROM rewards"), [])
        self.assertEqual(self.rows("SELECT * FROM nutrient_inventory"), [])

    def test_missing_and_blank_client_headers_are_bad_requests(self):
        for client_id in (None, "", "   "):
            with self.subTest(client_id=client_id):
                self.assert_api_error(self.get_mission(client_id), 400)

    def test_incomplete_stored_completion_is_reported_without_granting_a_reward(self):
        self.start("m-a", sensors=SENSORS[:5])
        self.finish("m-a", SENSORS[:5], grant_reward=False)
        with self.assertLogs(app.logger):
            self.assert_api_error(self.get_mission(), 503)
        self.assertEqual(self.rows("SELECT * FROM rewards"), [])
        self.assertEqual(self.rows("SELECT * FROM nutrient_inventory"), [])

    def test_reads_completion_approved_by_api_03(self):
        self.start("m-a", sensors=SENSORS[:5])
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("INSERT INTO collection_sessions VALUES ('s1', 'client-a', 'collecting', ?, NULL)", (NOW,))
        # Equatorial arc lengths give an independent expected distance.
        average = fsum(6_371_008.8 * radians((b - a) * 0.0002) for a, b in combinations(range(5), 2)) / 10
        written = self.client.post(
            "/api/v1/collection/sessions/s1/measurements", headers={"X-Client-Id": "client-a"},
            json={
                "batchId": "done", "measurements": [],
                "completion": {"sensorIds": SENSORS[:5], "averageDistanceMeters": average},
            },
        )
        self.assertEqual(written.status_code, 200)
        read = self.get_mission()
        self.assertEqual(read.status_code, 200)
        self.assertEqual(read.get_json(), written.get_json())
        self.assertEqual(self.rows("SELECT COUNT(*) FROM rewards"), [(1,)])
        self.assertEqual(self.rows("SELECT SUM(quantity) FROM nutrient_inventory"), [(1,)])

    def test_missing_database_returns_503_without_reinitializing_it(self):
        missing = self.database_path.with_name("missing.db")
        with patch.dict(app.config, {"DATABASE_PATH": missing}), self.assertLogs(app.logger):
            self.assert_api_error(self.get_mission(), 503)
        self.assertFalse(missing.exists())

    def next_mission(self, client_id="client-a"):
        return app.test_client().post(
            "/api/v1/mission/next", headers={"X-Client-Id": client_id}, json={},
        )

    def test_next_mission_starts_at_zero_and_preserves_existing_data(self):
        self.start("m-old", sensors=SENSORS[:5])
        self.finish("m-old", SENSORS[:5])
        with closing(connect_db(self.database_path)) as db, db:
            db.execute(
                "INSERT INTO collection_sessions VALUES ('s-old', 'client-a', 'closed', ?, ?)",
                (NOW, NOW),
            )
            db.execute("INSERT INTO measurement_batches VALUES ('s-old', 'b1', 1, 0, 'hash', '{}')")
            db.execute(
                """INSERT INTO measurements
                   (session_id, batch_id, sensor_id, measured_at, temperature_c, co2_ppm)
                   VALUES ('s-old', 'b1', 'sensor 01', ?, 25.1, 710)""",
                (NOW,),
            )
            db.execute(
                """INSERT INTO game_states (client_id, growth, stage, temperature_state, co2_state)
                   VALUES ('client-a', 42, 'growing', 'normal', 'high')"""
            )
            db.execute("INSERT INTO nutrient_inventory VALUES ('client-a', 'advanced', 3)")
        queries = [
            "SELECT * FROM missions WHERE mission_id = 'm-old'",
            "SELECT * FROM collection_sessions",
            "SELECT * FROM measurement_batches",
            "SELECT * FROM measurements",
            "SELECT * FROM mission_sensors ORDER BY accepted_order",
            "SELECT * FROM rewards",
            "SELECT * FROM game_states",
            "SELECT * FROM nutrient_inventory",
        ]
        before = [self.rows(query) for query in queries]

        response = self.next_mission()
        self.assertEqual(response.status_code, 201)
        payload = response.get_json()
        mission_id = payload["data"]["missionId"]
        self.assertTrue(mission_id)
        self.assertNotEqual(mission_id, "m-old")
        self.assertEqual(payload, {
            "status": "OK", "message": "성공", "data": {
                "missionId": mission_id, "distinctCount": 0, "goal": 5, "state": "collecting",
            },
        })
        current = self.get_mission().get_json()["data"]
        self.assertEqual(current, {
            **payload["data"], "sensorIds": [], "averageDistanceMeters": None, "reward": None,
        })
        client_id, started_at = self.rows(
            "SELECT client_id, started_at FROM missions WHERE state = 'collecting'"
        )[0]
        self.assertEqual(client_id, "client-a")
        self.assertEqual(datetime.fromisoformat(started_at).tzinfo, UTC)
        self.assertEqual([self.rows(query) for query in queries], before)

    def test_api_03_counts_a_previous_sensor_in_the_new_mission(self):
        self.start("m-old", sensors=SENSORS[:5])
        self.finish("m-old", SENSORS[:5])
        with closing(connect_db(self.database_path)) as db, db:
            db.execute(
                "INSERT INTO collection_sessions VALUES ('s-old', 'client-a', 'closed', ?, ?)",
                (NOW, NOW),
            )
            db.execute("INSERT INTO measurement_batches VALUES ('s-old', 'old-batch', 1, 0, 'fixture', '{}')")
            db.execute(
                """INSERT INTO measurements (session_id, batch_id, sensor_id, measured_at, temperature_c, co2_ppm)
                   VALUES ('s-old', 'old-batch', 'sensor 01', ?, 25.1, 710)""",
                (NOW,),
            )
        next_start = "2026-11-30T05:00:00.100000Z"
        session_start = "2026-11-30T05:00:00.200000Z"
        with patch("routes_mission.datetime") as clock:
            clock.now.return_value = datetime.fromisoformat(next_start)
            next_response = self.next_mission()
        self.assertEqual(next_response.status_code, 201)
        mission_id = next_response.get_json()["data"]["missionId"]

        headers = {"X-Client-Id": "client-a"}
        with patch("routes_collection.datetime") as clock:
            clock.now.return_value = datetime.fromisoformat(session_start)
            started = self.client.post("/api/v1/collection/sessions", headers=headers, json={})
        self.assertEqual(started.status_code, 201)
        session_id = started.get_json()["data"]["sessionId"]

        def post_reading(measured_at):
            return self.client.post(
                f"/api/v1/collection/sessions/{session_id}/measurements",
                headers=headers,
                json={
                    "batchId": "new-batch",
                    "measurements": [{
                        "sensorId": "sensor 01", "measuredAt": measured_at, "temperatureC": 25.1, "co2Ppm": 710,
                    }],
                    "completion": None,
                },
            )

        with patch("measurement_batches._utc_now", return_value=session_start):
            for old_time in (NOW, next_start):
                rejected = post_reading(old_time)
                self.assertEqual(rejected.status_code, 422)
                self.assertEqual(rejected.get_json()["data"]["rejectedMeasurements"][0]["reason"],
                                 "before_collection_start")
            self.assertEqual(self.get_mission().get_json()["data"]["sensorIds"], [])
            accepted = post_reading(session_start)
        self.assertEqual(accepted.status_code, 200)
        self.assertEqual(accepted.get_json()["data"]["missionId"], mission_id)
        self.assertEqual(accepted.get_json()["data"]["distinctCount"], 1)
        current = self.get_mission().get_json()["data"]
        self.assertEqual((current["missionId"], current["sensorIds"]), (mission_id, ["sensor 01"]))
        self.assertEqual(self.rows("SELECT COUNT(*) FROM mission_sensors WHERE mission_id = 'm-old'"), [(5,)])

    def test_next_mission_rejects_an_incomplete_current_mission(self):
        self.start("m-old", started_at=OLDER, sensors=SENSORS[:5])
        self.finish("m-old", SENSORS[:5])
        self.start("m-active")
        self.assert_api_error(self.next_mission(), 409)
        self.assertEqual(self.rows("SELECT mission_id FROM missions ORDER BY mission_id"),
                         [("m-active",), ("m-old",)])

    def test_next_mission_does_not_create_a_first_mission_or_use_another_users_completion(self):
        self.start("m-b", client_id="client-b", sensors=SENSORS[:5])
        self.finish("m-b", SENSORS[:5])
        self.assert_api_error(self.next_mission(), 404)
        self.assert_api_error(self.next_mission("unknown"), 404)
        self.assertEqual(self.rows("SELECT mission_id FROM missions"), [("m-b",)])
        self.assertEqual(self.rows("SELECT client_id FROM users ORDER BY client_id"),
                         [("client-a",), ("client-b",)])

    def test_next_mission_rejects_invalid_header_or_body(self):
        self.start("m-old", sensors=SENSORS[:5])
        self.finish("m-old", SENSORS[:5])
        path = "/api/v1/mission/next"
        headers = {"X-Client-Id": "client-a"}
        for request in [
            {"json": {}}, {"headers": {"X-Client-Id": "  "}, "json": {}},
            {"headers": headers}, {"headers": headers, "json": []},
            {"headers": headers, "data": "{", "content_type": "application/json"},
            {"headers": headers, "json": {"missionId": "m-old"}},
        ]:
            with self.subTest(request=request):
                self.assert_api_error(self.client.post(path, **request), 400)
        self.assertEqual(self.rows("SELECT mission_id FROM missions"), [("m-old",)])

    def test_concurrent_next_requests_create_only_one_collecting_mission(self):
        self.start("m-old", sensors=SENSORS[:5])
        self.finish("m-old", SENSORS[:5])
        ready = Barrier(2, timeout=5)

        def request_next():
            ready.wait()
            return self.next_mission()

        with ThreadPoolExecutor(max_workers=2) as executor:
            requests = [executor.submit(request_next) for _ in range(2)]
            responses = [result.result(timeout=10) for result in requests]
        self.assertEqual(sorted(response.status_code for response in responses), [201, 409])
        winner = next(response for response in responses if response.status_code == 201)
        mission_id = winner.get_json()["data"]["missionId"]
        self.assertEqual(self.rows("SELECT mission_id FROM missions WHERE state = 'collecting'"), [(mission_id,)])
        self.assert_api_error(self.next_mission(), 409)

    def test_next_mission_insert_failure_preserves_old_mission(self):
        self.start("m-old", sensors=SENSORS[:5])
        self.finish("m-old", SENSORS[:5])
        with closing(connect_db(self.database_path)) as db, db:
            db.executescript(
                """CREATE TRIGGER fail_next_mission BEFORE INSERT ON missions
                   BEGIN SELECT RAISE(ABORT, 'test failure'); END;"""
            )
        with self.assertLogs(app.logger):
            self.assert_api_error(self.next_mission(), 503)
        self.assertEqual(self.rows("SELECT mission_id, state FROM missions"), [("m-old", "completed")])
        self.assertEqual(self.get_mission().get_json()["data"]["reward"], {"grade": "advanced", "quantity": 1})
