from contextlib import closing
from itertools import combinations
from math import fsum, radians
from pathlib import Path
from tempfile import TemporaryDirectory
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
