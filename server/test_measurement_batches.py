from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from datetime import UTC, datetime
from itertools import combinations
from math import fsum, nextafter, radians
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Barrier
import unittest
from unittest.mock import patch

from app import app, connect_db, init_db
from measurement_batches import _grade


NOW = "2026-11-30T05:00:00Z"
SENSOR_IDS = [f"sensor {i:02d}" for i in range(1, 7)]


class MeasurementBatchTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.database_path = Path(directory.name) / "measurements.db"
        init_db(self.database_path)
        config = patch.dict(app.config, {"DATABASE_PATH": self.database_path})
        config.start()
        self.addCleanup(config.stop)
        clock = patch("measurement_batches._utc_now", return_value=NOW)
        clock.start()
        self.addCleanup(clock.stop)
        self.coordinates = {sensor: i * 0.0002 for i, sensor in enumerate(SENSOR_IDS)}
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("INSERT INTO users VALUES ('client-a')")
            db.execute(
                "INSERT INTO collection_sessions VALUES ('s1', 'client-a', 'collecting', ?, NULL)", (NOW,)
            )
            db.execute(
                "INSERT INTO missions VALUES ('m1', 'client-a', 'collecting', NULL, ?, NULL)", (NOW,)
            )
            db.executemany(
                "INSERT INTO sensors (sensor_id, lat, lon, enabled) VALUES (?, 0, ?, 1)",
                self.coordinates.items(),
            )

    def rows(self, query):
        with closing(connect_db(self.database_path, existing_only=True)) as db:
            return db.execute(query).fetchall()

    def post(self, batch, rows=(), completion=None, *, client="client-a", session="s1"):
        return app.test_client().post(
            f"/api/v1/collection/sessions/{session}/measurements",
            headers={"X-Client-Id": client},
            json={"batchId": batch, "measurements": list(rows), "completion": completion},
        )

    def reading(self, sensor, timestamp=NOW, **fields):
        return {
            "sensorId": sensor, "measuredAt": timestamp, "temperatureC": 25.1, "co2Ppm": 710,
            **fields,
        }

    def distance(self, sensors):
        # These fixtures are on the equator; arc length is longitude delta times radius.
        return fsum(
            6_371_008.8 * radians(abs(self.coordinates[a] - self.coordinates[b]))
            for a, b in combinations(sensors, 2)
        ) / 10

    def completion(self, sensors=None):
        if sensors is None:
            sensors = max(combinations(SENSOR_IDS, 5), key=self.distance)
        return {"sensorIds": list(sensors), "averageDistanceMeters": self.distance(sensors)}

    def assert_error(self, response, status, *, reason=None):
        self.assertEqual(response.status_code, status)
        self.assertEqual(set(response.get_json()), {"status", "message", "data"})
        self.assertEqual(response.get_json()["status"], "ERROR")
        data = response.get_json()["data"]
        if reason is None:
            self.assertIsNone(data)
        else:
            self.assertEqual([row["reason"] for row in data["rejectedMeasurements"]], [reason])

    def assert_no_reward(self):
        self.assertEqual(self.rows("SELECT * FROM rewards"), [])
        self.assertEqual(self.rows("SELECT * FROM nutrient_inventory"), [])
        self.assertEqual(self.rows("SELECT state FROM missions"), [("collecting",)])

    def test_valid_measurements_are_saved_and_candidates_are_unique(self):
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("UPDATE sensors SET lon = NULL WHERE sensor_id = 'sensor 02'")
        first = self.reading("sensor 01", rssi=-65)
        response = self.post("b1", [
            first, self.reading("sensor 01", "2026-11-30T05:00:00+00:00"),
            self.reading("sensor 02"), self.reading("sensor 03", co2Ppm=-1),
            self.reading("sensor 04", "2026-11-31T05:00:00Z"),
            self.reading("sensor 05", temperatureC=True),
        ])
        self.assertEqual(response.status_code, 200)
        data = response.get_json()["data"]
        rejected = data.pop("rejectedMeasurements")
        self.assertEqual([(row["index"], row["reason"]) for row in rejected], [
            (1, "duplicate_observation"), (3, "invalid_measurement"),
            (4, "invalid_measurement"), (5, "invalid_measurement"),
        ])
        self.assertEqual(data, {
            "accepted": 2, "rejected": 4, "missionId": "m1", "distinctCount": 1,
            "goal": 5, "reward": None,
        })
        self.assertEqual(self.rows("SELECT sensor_id, measured_at, rssi FROM measurements ORDER BY sensor_id"),
                         [("sensor 01", NOW, -65), ("sensor 02", NOW, None)])
        followup = self.post("b2", [self.reading("sensor 01", "2026-11-30T05:00:01Z")])
        self.assertEqual(followup.get_json()["data"]["distinctCount"], 1)
        self.assertEqual(self.rows("SELECT sensor_id, accepted_order FROM mission_sensors"),
                         [("sensor 01", 1)])

    def test_future_readings_are_accepted_through_sixty_seconds_inclusive(self):
        boundary = self.reading("sensor 01", "2026-11-30T05:01:00Z")
        inside = self.reading("sensor 02", "2026-11-30T05:00:59.999999Z")
        outside = self.reading("sensor 03", "2026-11-30T05:01:00.000001Z")
        response = self.post("b1", [boundary, inside, outside])

        self.assertEqual(response.status_code, 200)
        data = response.get_json()["data"]
        self.assertEqual((data["accepted"], data["rejected"], data["distinctCount"]), (2, 1, 2))
        self.assertEqual(data["rejectedMeasurements"], [
            {"index": 2, "measurement": outside, "reason": "future_measured_at"},
        ])
        self.assertEqual(self.rows("SELECT sensor_id FROM measurements ORDER BY sensor_id"),
                         [("sensor 01",), ("sensor 02",)])
        self.assert_error(self.post("b2", [outside]), 422, reason="future_measured_at")

    def test_rejected_values_are_not_stored_and_replay_restores_them(self):
        future = self.reading("sensor 02", "2026-11-30T05:02:00Z")
        readings = [self.reading("sensor 01"), future]
        response = self.post("mixed", readings)
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.get_json()["data"]["rejectedMeasurements"][0]["measurement"], future)
        self.assertEqual(self.rows(
            """SELECT json_type(response_json, '$.data.rejectedMeasurements[0].measurement'),
                      json_extract(response_json, '$.data.rejectedMeasurements[0].reason')
               FROM measurement_batches"""
        ), [(None, "future_measured_at")])
        self.assertEqual(self.post("mixed", readings).get_json(), response.get_json())

    def test_mixed_unknown_sensor_is_reported_and_valid_rows_are_saved_and_replayed(self):
        unknown = self.reading("sensor 07")
        unknown_only = self.post("unknown-only", [unknown])
        self.assert_error(unknown_only, 404, reason="unregistered_sensor")
        malformed = self.reading("sensor 01", gps={"lat": 12, "lon": 34})
        readings = [unknown, self.reading("sensor 01"), malformed]
        response = self.post("mixed", readings)
        self.assertEqual(response.status_code, 200)
        data = response.get_json()["data"]
        self.assertEqual((data["accepted"], data["rejected"], data["distinctCount"]), (1, 2, 1))
        self.assertEqual(data["rejectedMeasurements"], [
            {"index": 0, "measurement": unknown, "reason": "unregistered_sensor"},
            {"index": 2, "measurement": self.reading("sensor 01"), "reason": "invalid_measurement"},
        ])

        with closing(connect_db(self.database_path)) as db, db:
            db.execute("INSERT INTO sensors (sensor_id, enabled) VALUES ('sensor 07', 1)")
        replay = self.post("mixed", readings)
        self.assertEqual(replay.get_json(), response.get_json())
        self.assert_error(self.post("mixed", readings[1:]), 409)
        self.assertEqual(self.rows("SELECT sensor_id FROM measurements"), [("sensor 01",)])

    def test_mixed_completion_preserves_atomicity_and_returns_rejections(self):
        sensors = SENSOR_IDS[:5]
        readings = [self.reading(sensor) for sensor in sensors] + [self.reading("sensor 07")]
        expected_rejection = [{"index": 5, "measurement": readings[5], "reason": "unregistered_sensor"}]
        completion = self.completion(sensors)
        invalid = self.post("b1", readings, {**completion, "averageDistanceMeters": -1})
        self.assertEqual(invalid.status_code, 422)
        self.assertEqual(invalid.get_json()["data"]["rejectedMeasurements"], expected_rejection)
        self.assertEqual(self.rows("SELECT * FROM measurements"), [])
        self.assert_no_reward()

        finished = self.post("b1", readings, completion)
        self.assertEqual(finished.status_code, 200)
        data = finished.get_json()["data"]
        self.assertEqual(data["state"], "completed")
        self.assertEqual(data["rejectedMeasurements"], expected_rejection)
        self.assertEqual(self.rows("SELECT COUNT(*) FROM measurements"), [(5,)])
        self.assertEqual(self.rows("SELECT COUNT(*) FROM rewards"), [(1,)])
        self.assertEqual(self.post("b1", readings, completion).get_json(), finished.get_json())

    def test_same_observation_is_rejected_across_batches_and_sessions_for_one_user(self):
        reading = self.reading("sensor 01")
        original = self.post("b1", [reading])
        self.assertEqual(original.status_code, 200)
        duplicate = self.reading("sensor 01", "2026-11-30T05:00:00.000000+00:00")
        self.assert_error(self.post("b2", [duplicate]), 422, reason="duplicate_observation")
        self.assertEqual(self.post("b1", [reading]).get_json(), original.get_json())
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("UPDATE collection_sessions SET state = 'closed', closed_at = started_at")
            db.execute(
                "INSERT INTO collection_sessions VALUES ('s2', 'client-a', 'collecting', ?, NULL)", (NOW,)
            )

        mixed = self.post("b3", [duplicate, self.reading("sensor 01", "2026-11-30T05:00:01Z")], session="s2")
        self.assertEqual(mixed.status_code, 200)
        data = mixed.get_json()["data"]
        self.assertEqual((data["accepted"], data["rejected"], data["distinctCount"]), (1, 1, 1))
        self.assertEqual(self.rows("SELECT session_id FROM measurements ORDER BY measurement_id"),
                         [("s1",), ("s2",)])

    def test_observation_must_be_at_or_after_the_mission_start(self):
        mission_start = "2026-11-30T05:00:00.900000Z"
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("UPDATE missions SET started_at = ?", (mission_start,))

        response = self.post("b1", [
            self.reading("sensor 01", "2026-11-30T05:00:00.899999Z"),
            self.reading("sensor 02", mission_start),
        ])
        self.assertEqual(response.status_code, 200)
        data = response.get_json()["data"]
        self.assertEqual((data["accepted"], data["rejected"], data["distinctCount"]), (1, 1, 1))
        self.assertEqual(self.rows("SELECT sensor_id, measured_at FROM measurements"), [("sensor 02", mission_start)])
        self.assertEqual(self.rows("SELECT sensor_id FROM mission_sensors"), [("sensor 02",)])

    def test_concurrent_batches_do_not_store_the_same_observation_twice(self):
        ready = Barrier(2, timeout=5)
        reading = self.reading("sensor 01")

        def send(batch_id):
            ready.wait()
            return self.post(batch_id, [reading]).status_code

        with ThreadPoolExecutor(max_workers=2) as executor:
            statuses = sorted(executor.map(send, ["b1", "b2"]))
        self.assertEqual(statuses, [200, 422])
        self.assertEqual(self.rows("SELECT COUNT(*) FROM measurements"), [(1,)])
        self.assertEqual(self.rows("SELECT COUNT(*) FROM mission_sensors"), [(1,)])

    def test_retry_returns_original_progress_and_content_changes_conflict_after_close(self):
        first = self.post("b1", [self.reading("sensor 01")])
        self.assertEqual(first.status_code, 200)
        self.assertEqual(self.post("b2", [self.reading("sensor 02")]).status_code, 200)
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("UPDATE collection_sessions SET state = 'closed', closed_at = started_at")
        replay = self.post("b1", [self.reading("sensor 01")])
        self.assertEqual(replay.status_code, 200)
        self.assertEqual(replay.get_json(), first.get_json())
        self.assert_error(self.post("b1", [self.reading("sensor 02")]), 409)
        self.assert_error(self.post("b3", [self.reading("sensor 01")]), 409)
        self.assert_error(self.post("b1", [self.reading("sensor 01")], client="other"), 404)
        self.assertEqual(self.rows("SELECT COUNT(*) FROM measurements"), [(2,)])

    def test_invalid_request_session_and_sensor_and_no_implicit_mission(self):
        headers = {"X-Client-Id": "client-a"}
        path = "/api/v1/collection/sessions/s1/measurements"
        self.assert_error(app.test_client().post(path, headers=headers, json={"batchId": "b"}), 400)
        self.assert_error(self.post("b0", client=" "), 400)
        self.assert_error(self.post("b0", session="unknown"), 404)
        self.assert_error(self.post("b0", [self.reading("sensor 97")]), 404, reason="unregistered_sensor")
        self.assert_error(self.post("b0", [self.reading("sensor 01", co2Ppm=-1)]), 422, reason="invalid_measurement")
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("DELETE FROM missions")
        self.assert_error(self.post("b0", [self.reading("sensor 01")]), 409)
        self.assertEqual(self.rows("SELECT * FROM measurement_batches"), [])
        self.assertEqual(self.rows("SELECT * FROM missions"), [])
        self.assertEqual(self.rows("SELECT * FROM game_states"), [])

    def test_five_readings_do_not_complete_or_grant_reward(self):
        response = self.post("readings", [self.reading(sensor) for sensor in SENSOR_IDS[:5]])
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.get_json()["data"]["distinctCount"], 5)
        self.assert_no_reward()

    def test_completion_rejects_duplicates_ineligible_candidates_and_wrong_scores(self):
        self.assertEqual(self.post("b1", [self.reading(sensor) for sensor in SENSOR_IDS]).status_code, 200)
        best = self.completion()
        self.assert_error(self.post("not-max", completion=self.completion(SENSOR_IDS[:5])), 422)
        self.assert_error(self.post("wrong-distance", completion={
            **best, "averageDistanceMeters": best["averageDistanceMeters"] + 1,
        }), 422)
        self.assert_error(self.post("duplicate", completion={
            **best, "sensorIds": [SENSOR_IDS[0]] * 5,
        }), 422)
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("UPDATE sensors SET enabled = 0 WHERE sensor_id = ?", (best["sensorIds"][0],))
        self.assert_error(self.post("disabled-candidate", completion=best), 422)
        self.assert_no_reward()
        self.assertEqual(self.rows("SELECT COUNT(*) FROM measurement_batches"), [(1,)])

    def test_completion_stores_server_score_and_awards_exactly_once(self):
        best = self.completion()
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("INSERT INTO nutrient_inventory VALUES ('client-a', 'advanced', 2)")
        response = self.post("finish", [self.reading(sensor) for sensor in SENSOR_IDS], best)
        self.assertEqual(response.status_code, 200)
        data = response.get_json()["data"]
        self.assertEqual(set(data), {
            "missionId", "sensorIds", "distinctCount", "goal", "state", "averageDistanceMeters", "reward",
        })
        self.assertEqual(data["state"], "completed")
        self.assertEqual(data["sensorIds"], best["sensorIds"])
        self.assertAlmostEqual(data["averageDistanceMeters"], best["averageDistanceMeters"], places=8)
        self.assertEqual(data["reward"], {"grade": "advanced", "quantity": 1})
        self.assertEqual(self.rows("SELECT sensor_id FROM mission_sensors WHERE selected = 1 ORDER BY sensor_id"),
                         [(sensor,) for sensor in best["sensorIds"]])
        repeated = self.post("finish", [self.reading(sensor) for sensor in SENSOR_IDS], best)
        self.assertEqual(repeated.get_json(), response.get_json())
        self.assert_error(self.post("finish-again", completion=best), 409)
        late = self.post("late", [self.reading("sensor 01", "2026-11-30T05:00:01Z")])
        self.assertEqual(late.status_code, 200)
        self.assertIsNone(late.get_json()["data"]["reward"])
        self.assertEqual(self.rows("SELECT COUNT(*) FROM measurements"), [(7,)])
        self.assertEqual(self.rows("SELECT grade, quantity FROM nutrient_inventory"), [("advanced", 3)])
        self.assertEqual(self.rows("SELECT COUNT(*) FROM rewards"), [(1,)])

    def test_after_completion_additional_measurements_only_update_the_record(self):
        with closing(connect_db(self.database_path)) as db, db:
            db.execute(
                """INSERT INTO game_states (client_id, growth, stage, temperature_state, co2_state)
                   VALUES ('client-a', 42, 'growing', 'normal', 'normal')"""
            )

        selected = SENSOR_IDS[:5]
        with patch("measurement_batches._utc_now", return_value=NOW):
            finished = self.post("finish", [self.reading(sensor) for sensor in selected],
                                 self.completion(selected))
        self.assertEqual(finished.status_code, 200)
        queries = ["SELECT * FROM game_states", "SELECT * FROM missions",
                   "SELECT * FROM mission_sensors", "SELECT * FROM rewards", "SELECT * FROM nutrient_inventory"]
        before = [self.rows(query) for query in queries]

        later = "2026-11-30T05:10:00Z"
        with patch("measurement_batches._utc_now", return_value=later):
            recorded = self.post("late", [self.reading(SENSOR_IDS[5], later, temperatureC=35, co2Ppm=2100)])
        self.assertEqual(recorded.status_code, 200)
        data = recorded.get_json()["data"]
        self.assertEqual((data["accepted"], data["distinctCount"], data["reward"]), (1, 5, None))
        self.assertEqual(self.rows("SELECT sensor_id FROM measurements WHERE batch_id = 'late'"), [(SENSOR_IDS[5],)])
        self.assertEqual([self.rows(query) for query in queries], before)

    def test_inventory_failure_rolls_back_completion_and_same_batch_measurements(self):
        with closing(connect_db(self.database_path)) as db, db:
            db.executescript(
                """CREATE TRIGGER fail_inventory BEFORE INSERT ON nutrient_inventory
                   BEGIN SELECT RAISE(ABORT, 'test failure'); END;"""
            )
        with self.assertLogs(app.logger):
            response = self.post("finish", [self.reading(sensor) for sensor in SENSOR_IDS], self.completion())
        self.assert_error(response, 503)
        self.assert_no_reward()
        self.assertEqual(self.rows("SELECT * FROM mission_sensors"), [])
        self.assertEqual(self.rows("SELECT * FROM measurements"), [])
        self.assertEqual(self.rows("SELECT * FROM measurement_batches"), [])

    def test_concurrent_completions_only_grant_one_reward(self):
        self.assertEqual(self.post("b1", [self.reading(sensor) for sensor in SENSOR_IDS]).status_code, 200)
        ready = Barrier(2, timeout=5)
        completion = self.completion()

        def complete(batch_id):
            ready.wait()
            return self.post(batch_id, completion=completion).status_code

        with ThreadPoolExecutor(max_workers=2) as executor:
            statuses = sorted(executor.map(complete, ["finish-1", "finish-2"]))
        self.assertEqual(statuses, [200, 409])
        self.assertEqual(self.rows("SELECT COUNT(*) FROM rewards"), [(1,)])
        self.assertEqual(self.rows("SELECT SUM(quantity) FROM nutrient_inventory"), [(1,)])

    def test_gradings_at_exact_thresholds(self):
        self.assertEqual(_grade(nextafter(50, 0)), "basic")
        self.assertEqual(_grade(50), "advanced")
        self.assertEqual(_grade(nextafter(100, 0)), "advanced")
        self.assertEqual(_grade(100), "premium")

    def close_session(self, *, client="client-a", session="s1"):
        return app.test_client().post(
            f"/api/v1/collection/sessions/{session}/close",
            headers={"X-Client-Id": client},
            json={},
        )

    def test_closes_below_goal_without_changing_measurements_or_mission(self):
        payload = [self.reading("sensor 01")]
        batch = self.post("b1", payload)
        self.assertEqual(batch.status_code, 200)
        self.assertEqual(batch.get_json()["data"]["distinctCount"], 1)

        closed = self.close_session()
        self.assertEqual(closed.status_code, 200)
        self.assertEqual(closed.get_json(), {
            "status": "OK", "message": "성공", "data": {"sessionId": "s1", "state": "closed"},
        })
        state, closed_at = self.rows("SELECT state, closed_at FROM collection_sessions")[0]
        self.assertEqual(state, "closed")
        self.assertTrue(closed_at.endswith("Z"))
        self.assertEqual(datetime.fromisoformat(closed_at).tzinfo, UTC)
        self.assert_error(self.close_session(), 409)
        self.assertEqual(self.rows("SELECT closed_at FROM collection_sessions"), [(closed_at,)])

        self.assert_error(self.post("late", payload), 409)
        replay = self.post("b1", payload)
        self.assertEqual(replay.status_code, 200)
        self.assertEqual(replay.get_json(), batch.get_json())
        self.assertEqual(self.rows("SELECT COUNT(*) FROM measurements"), [(1,)])
        self.assertEqual(self.rows("SELECT sensor_id FROM mission_sensors"), [("sensor 01",)])
        self.assert_no_reward()

    def test_close_with_no_mission_does_not_create_one(self):
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("DELETE FROM missions")
        self.assertEqual(self.close_session().status_code, 200)
        self.assertEqual(self.rows("SELECT state FROM collection_sessions"), [("closed",)])
        self.assertEqual(self.rows("SELECT * FROM missions"), [])
        self.assertEqual(self.rows("SELECT * FROM rewards"), [])

    def test_close_validates_header_body_and_session_owner(self):
        client = app.test_client()
        path = "/api/v1/collection/sessions/s1/close"
        self.assert_error(client.post(path, json={}), 400)
        self.assert_error(self.close_session(client="  "), 400)
        self.assert_error(client.post(path, headers={"X-Client-Id": "client-a"}), 400)
        self.assert_error(
            client.post(path, headers={"X-Client-Id": "client-a"}, json={"completion": True}), 400
        )
        self.assert_error(self.close_session(session="unknown"), 404)
        self.assert_error(self.close_session(client="other"), 404)
        self.assertEqual(self.rows("SELECT state, closed_at FROM collection_sessions"), [("collecting", None)])

    def test_final_batch_and_reward_survive_close_and_replay(self):
        readings = [self.reading(sensor) for sensor in SENSOR_IDS]
        completion = self.completion()
        final = self.post("finish", readings, completion)
        self.assertEqual(final.status_code, 200)

        queries = [
            "SELECT * FROM measurements ORDER BY measurement_id",
            "SELECT * FROM missions",
            "SELECT * FROM mission_sensors ORDER BY accepted_order",
            "SELECT * FROM rewards",
            "SELECT * FROM nutrient_inventory",
        ]
        before = [self.rows(query) for query in queries]
        self.assertEqual(self.close_session().status_code, 200)
        self.assertEqual([self.rows(query) for query in queries], before)

        replay = self.post("finish", readings, completion)
        self.assertEqual(replay.status_code, 200)
        self.assertEqual(replay.get_json(), final.get_json())
        self.assert_error(self.post("finish-again", completion=completion), 409)
        self.assertEqual(self.rows("SELECT SUM(quantity) FROM nutrient_inventory"), [(1,)])

    def test_concurrent_final_batch_and_close_have_consistent_results(self):
        ready = Barrier(2, timeout=5)
        readings = [self.reading(sensor) for sensor in SENSOR_IDS]
        completion = self.completion()

        def finish():
            ready.wait()
            return self.post("finish", readings, completion)

        def close():
            ready.wait()
            return self.close_session()

        with ThreadPoolExecutor(max_workers=2) as executor:
            final_request = executor.submit(finish)
            close_request = executor.submit(close)
            final = final_request.result(timeout=10)
            self.assertEqual(close_request.result(timeout=10).status_code, 200)

        self.assertEqual(self.rows("SELECT state FROM collection_sessions"), [("closed",)])
        if final.status_code == 200:
            self.assertEqual(self.rows("SELECT state FROM missions"), [("completed",)])
            self.assertEqual(self.rows("SELECT COUNT(*) FROM measurements"), [(len(SENSOR_IDS),)])
            self.assertEqual(self.rows("SELECT COUNT(*) FROM rewards"), [(1,)])
            self.assertEqual(self.rows("SELECT SUM(quantity) FROM nutrient_inventory"), [(1,)])
        else:
            self.assert_error(final, 409)
            self.assertEqual(self.rows("SELECT * FROM measurements"), [])
            self.assertEqual(self.rows("SELECT * FROM measurement_batches"), [])
            self.assertEqual(self.rows("SELECT * FROM mission_sensors"), [])
            self.assert_no_reward()

    def test_close_database_failure_leaves_session_open(self):
        with closing(connect_db(self.database_path)) as db, db:
            db.executescript(
                """CREATE TRIGGER fail_session_close BEFORE UPDATE ON collection_sessions
                   BEGIN SELECT RAISE(ABORT, 'test failure'); END;"""
            )
        with self.assertLogs(app.logger):
            response = self.close_session()
        self.assert_error(response, 503)
        self.assertEqual(self.rows("SELECT state, closed_at FROM collection_sessions"), [("collecting", None)])
