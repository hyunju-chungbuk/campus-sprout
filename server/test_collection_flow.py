from contextlib import closing
from datetime import datetime, timedelta
from io import BytesIO
from itertools import combinations
import json
from math import degrees, fsum, radians
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from app import app, connect_db, init_db
from measurement_batches import BatchError, _validate_selection


NOW = "2026-11-30T05:00:00Z"
SENSORS = [f"sensor {number:02d}" for number in range(1, 7)]
EARTH_RADIUS = 6_371_008.8


class CollectionFlowTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.database_path = Path(directory.name) / "flow.db"
        init_db(self.database_path)
        config = patch.dict(app.config, {"DATABASE_PATH": self.database_path})
        config.start()
        self.addCleanup(config.stop)
        self.client = app.test_client()

    def rows(self, query):
        with closing(connect_db(self.database_path, existing_only=True)) as db:
            return db.execute(query).fetchall()

    def request(self, method, path, client_id="client-a", **options):
        return self.client.open(f"/api/v1{path}", method=method, headers={"X-Client-Id": client_id}, **options)

    def post(self, path, client_id="client-a", body=None):
        return self.request("POST", path, client_id, json={} if body is None else body)

    def get_mission(self, client_id="client-a"):
        response = self.request("GET", "/mission/current", client_id)
        self.assertEqual(response.status_code, 200)
        return response.get_json()["data"]

    def assert_status(self, response, code):
        self.assertEqual(response.status_code, code, response.get_json())
        return response.get_json()["data"]

    def register_sensor_map(self):
        positions = {sensor: index for index, sensor in enumerate(SENSORS)}

        def spread(group):
            return sum(abs(positions[a] - positions[b]) for a, b in combinations(group, 2))

        best = max(combinations(SENSORS, 5), key=spread)
        # Place the optimum just below the 50 m reward boundary.
        step = degrees(49.999 * 10 / (EARTH_RADIUS * spread(best)))
        longitudes = {sensor: position * step for sensor, position in positions.items()}
        records = [
            {"sensor": sensor, "latitude": 0, "longitude": longitude,
             "time": "Mon Nov 30 14:00:00 2026", "mode": "direct"}
            for sensor, longitude in longitudes.items()
        ]
        with patch("routes_collection.urlopen", return_value=BytesIO(json.dumps(records).encode())):
            listed = self.request("GET", "/sensors")
        self.assertEqual(len(self.assert_status(listed, 200)["sensors"]), 6)
        return best, longitudes

    def test_first_collection_through_completion_and_next_mission(self):
        best, longitudes = self.register_sensor_map()
        with patch("routes_collection.datetime") as clock:
            clock.now.return_value = datetime.fromisoformat(NOW) - timedelta(seconds=1)
            session_id = self.assert_status(self.post("/collection/sessions"), 201)["sessionId"]
        first = self.get_mission()
        self.assertEqual((first["state"], first["distinctCount"]), ("collecting", 0))
        self.assertEqual(self.rows(
            "SELECT growth, stage, temperature_state, co2_state, environment_updated_at FROM game_states"
        ), [(0, "sprout", "normal", "normal", None)])
        self.assertEqual(self.rows(
            "SELECT grade, quantity FROM nutrient_inventory ORDER BY grade"
        ), [("advanced", 0), ("basic", 0), ("premium", 0)])

        path = f"/collection/sessions/{session_id}"
        measurements = [
            {"sensorId": sensor, "measuredAt": NOW, "temperatureC": 32, "co2Ppm": 2100}
            for sensor in SENSORS
        ]
        readings = {"batchId": "readings", "measurements": measurements, "completion": None}
        other_session = self.assert_status(self.post("/collection/sessions", "client-b"), 201)["sessionId"]
        other_mission = self.get_mission("client-b")
        self.assertNotEqual(other_session, session_id)
        self.assertNotEqual(other_mission["missionId"], first["missionId"])
        self.assert_status(self.post(f"{path}/measurements", "client-b", readings), 404)
        self.assert_status(self.post(f"{path}/close", "client-b"), 404)
        self.assert_status(self.post("/collection/sessions"), 409)
        with patch("measurement_batches._utc_now", return_value=NOW):
            accepted = self.assert_status(self.post(f"{path}/measurements", body=readings), 200)
        self.assertEqual((accepted["accepted"], accepted["distinctCount"]), (6, 6))
        self.assertEqual(self.get_mission()["state"], "collecting")
        self.assertEqual(self.rows(
            "SELECT growth, temperature_state, co2_state, environment_updated_at FROM game_states "
            "WHERE client_id = 'client-a'"
        ), [(0, "high", "high", NOW)])

        def distance(group):
            return fsum(
                EARTH_RADIUS * radians(abs(longitudes[a] - longitudes[b]))
                for a, b in combinations(group, 2)
            ) / 10

        def submit(group, declared, batch_id):
            return self.post(f"{path}/measurements", body={
                "batchId": batch_id, "measurements": [],
                "completion": {"sensorIds": list(group), "averageDistanceMeters": declared},
            })

        actual = distance(best)
        self.assert_status(submit(SENSORS[:5], distance(SENSORS[:5]), "not-max"), 422)
        self.assert_status(submit(best, actual + 0.0101, "finish"), 422)
        self.assertEqual(self.rows("SELECT * FROM rewards"), [])
        declared = actual + 0.009
        completion = self.assert_status(submit(best, declared, "finish"), 200)
        self.assertGreater(declared, 50)
        self.assertAlmostEqual(completion["averageDistanceMeters"], 49.999, places=8)
        self.assertEqual(completion["reward"], {"grade": "basic", "quantity": 1})
        self.assertEqual(completion, self.get_mission())
        self.assertEqual(self.assert_status(submit(best, declared, "finish"), 200), completion)
        self.assert_status(submit(best, declared, "duplicate-finish"), 409)

        self.assert_status(self.post("/mission/next"), 409)
        self.assertEqual(self.get_mission()["missionId"], first["missionId"])
        history = [
            "SELECT * FROM rewards", "SELECT * FROM measurements ORDER BY measurement_id",
            "SELECT * FROM mission_sensors ORDER BY accepted_order",
            "SELECT * FROM nutrient_inventory ORDER BY client_id, grade",
            "SELECT * FROM game_states ORDER BY client_id",
        ]
        before = [self.rows(query) for query in history]

        self.assert_status(self.post(f"{path}/close"), 200)
        self.assert_status(self.post(f"{path}/close"), 409)
        following = self.assert_status(self.post("/mission/next"), 201)
        self.assertNotEqual(following["missionId"], first["missionId"])
        self.assertEqual(following["distinctCount"], 0)
        self.assertEqual(self.get_mission()["sensorIds"], [])
        self.assertEqual(self.get_mission("client-b"), other_mission)
        self.assert_status(self.post("/mission/next"), 409)
        self.assertEqual(self.assert_status(submit(best, declared, "finish"), 200), completion)
        self.assertEqual([self.rows(query) for query in history], before)
        self.assertEqual(self.rows("SELECT quantity FROM nutrient_inventory WHERE client_id = 'client-a' AND grade = 'basic'"), [(1,)])

    def test_existing_user_state_and_inventory_are_not_initialized_again(self):
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("INSERT INTO users VALUES ('client-a')")
            db.execute(
                """INSERT INTO game_states VALUES
                   ('client-a', 52, 'growing', 'low', 'high', ?, '2026-11-29')""",
                (NOW,),
            )
            db.execute("INSERT INTO nutrient_inventory VALUES ('client-a', 'advanced', 4)")
        before = self.rows("SELECT * FROM game_states")
        self.assert_status(self.post("/collection/sessions"), 201)
        self.assertEqual(self.get_mission()["distinctCount"], 0)
        self.assertEqual(self.rows("SELECT * FROM game_states"), before)
        self.assertEqual(
            self.rows("SELECT grade, quantity FROM nutrient_inventory ORDER BY grade"),
            [("advanced", 4), ("basic", 0), ("premium", 0)],
        )

    def test_start_collection_creates_only_missing_game_state_and_inventory(self):
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("INSERT INTO users VALUES ('client-a')")
            db.execute("INSERT INTO nutrient_inventory VALUES ('client-a', 'premium', 2)")

        self.assert_status(self.post("/collection/sessions"), 201)
        self.assertEqual(
            self.rows("SELECT growth, stage, temperature_state, co2_state, last_water_date FROM game_states"),
            [(0, "sprout", "normal", "normal", None)],
        )
        self.assertEqual(
            self.rows("SELECT grade, quantity FROM nutrient_inventory ORDER BY grade"),
            [("advanced", 0), ("basic", 0), ("premium", 2)],
        )

    def test_map_changes_do_not_change_the_active_missions_coordinates(self):
        best, longitudes = self.register_sensor_map()
        with patch("routes_collection.datetime") as clock:
            clock.now.return_value = datetime.fromisoformat(NOW)
            session_id = self.assert_status(self.post("/collection/sessions"), 201)["sessionId"]
        path = f"/collection/sessions/{session_id}/measurements"
        readings = [
            {"sensorId": sensor, "measuredAt": NOW, "temperatureC": 22, "co2Ppm": 700}
            for sensor in SENSORS
        ]
        with patch("measurement_batches._utc_now", return_value=NOW):
            self.assert_status(self.post(path, body={
                "batchId": "observations", "measurements": readings, "completion": None,
            }), 200)
        changed_sensor = best[0]
        new_records = [
            {"sensor": changed_sensor, "latitude": None, "longitude": None,
             "time": "Mon Nov 30 14:10:00 2026", "mode": "direct"},
            {"sensor": best[1], "latitude": 0, "longitude": 1,
             "time": "Mon Nov 30 14:10:00 2026", "mode": "direct"},
        ]

        def listed_longitudes(client_id):
            with patch("routes_collection.urlopen", return_value=BytesIO(json.dumps(new_records).encode())):
                listed = self.assert_status(self.request("GET", "/sensors", client_id), 200)["sensors"]
            return {sensor["sensorId"]: sensor["lon"] for sensor in listed}

        self.assertEqual(listed_longitudes("client-b")[changed_sensor], None)
        self.assertEqual(listed_longitudes("client-a"), longitudes)
        init_db(self.database_path)
        self.assertEqual(listed_longitudes("client-a"), longitudes)
        with self.assertLogs(app.logger, "WARNING"), patch("routes_collection.urlopen", side_effect=TimeoutError):
            fallback = self.assert_status(self.request("GET", "/sensors"), 200)
        self.assertEqual({sensor["sensorId"]: sensor["lon"] for sensor in fallback["sensors"]}, longitudes)

        average = fsum(
            EARTH_RADIUS * radians(abs(longitudes[a] - longitudes[b]))
            for a, b in combinations(best, 2)
        ) / 10
        completed = self.assert_status(self.post(path, body={
            "batchId": "finish", "measurements": [],
            "completion": {"sensorIds": list(best), "averageDistanceMeters": average},
        }), 200)
        self.assertAlmostEqual(completed["averageDistanceMeters"], average)
        self.assertEqual(completed["reward"], {"grade": "basic", "quantity": 1})

    def test_public_map_outage_never_pins_new_global_coordinates_or_exposes_another_mission(self):
        self.register_sensor_map()
        self.assert_status(self.post("/collection/sessions"), 201)
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("INSERT INTO sensors (sensor_id, lat, lon, enabled) VALUES ('sensor 07', 1, 2, 1)")
        before = self.rows("SELECT * FROM mission_sensor_coordinates")
        with self.assertLogs(app.logger, "WARNING"), patch("routes_collection.urlopen", side_effect=TimeoutError):
            catalog = self.assert_status(self.request("GET", "/sensors"), 200)["sensors"]
            self.assert_status(self.request("GET", "/sensors", "client-b"), 503)
        self.assertEqual(catalog[-1], {"sensorId": "sensor 07", "lat": None, "lon": None, "enabled": True})
        self.assertEqual(self.rows("SELECT * FROM mission_sensor_coordinates"), before)

    def test_unregistered_coordinates_can_be_added_to_an_active_mission(self):
        self.assert_status(self.post("/collection/sessions"), 201)
        _, longitudes = self.register_sensor_map()
        self.assertEqual(
            self.rows("SELECT sensor_id, lon FROM mission_sensor_coordinates ORDER BY sensor_id"),
            sorted(longitudes.items()),
        )

    def test_initialization_failure_rolls_back_user_session_and_state(self):
        with closing(connect_db(self.database_path)) as db, db:
            db.executescript(
                """CREATE TRIGGER fail_first_mission BEFORE INSERT ON missions
                   BEGIN SELECT RAISE(ABORT, 'test failure'); END;"""
            )
        with self.assertLogs(app.logger):
            self.assert_status(self.post("/collection/sessions"), 503)
        for table in ("users", "collection_sessions", "game_states", "nutrient_inventory", "missions"):
            self.assertEqual(self.rows(f"SELECT COUNT(*) FROM {table}"), [(0,)])

    def test_one_centimeter_is_inclusive_but_not_a_tolerance_for_a_worse_group(self):
        candidates = set(SENSORS)
        locations = {sensor: (0, 0, 1) for sensor in SENSORS}
        selected = SENSORS[:5]
        self.assertEqual(
            _validate_selection({"sensorIds": selected, "averageDistanceMeters": 0.01},
                                candidates, locations),
            (selected, 0.0),
        )
        with self.assertRaises(BatchError):
            _validate_selection({"sensorIds": selected, "averageDistanceMeters": 0.010001},
                                candidates, locations)

        step = 1e-8
        close_locations = {sensor: (0, index * step, 1) for index, sensor in enumerate(SENSORS)}
        submitted = fsum(EARTH_RADIUS * radians((b - a) * step)
                         for a, b in combinations(range(5), 2)) / 10
        with self.assertRaisesRegex(BatchError, "최대 평균 거리"):
            _validate_selection({"sensorIds": selected, "averageDistanceMeters": submitted},
                                candidates, close_locations)
