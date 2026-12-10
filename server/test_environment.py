from contextlib import closing
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from app import app, connect_db, init_db


NOW = "2026-11-30T05:00:00Z"


class EnvironmentUpdateTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.database_path = Path(directory.name) / "environment.db"
        init_db(self.database_path)
        config = patch.dict(app.config, {"DATABASE_PATH": self.database_path})
        config.start()
        self.addCleanup(config.stop)
        self.client = app.test_client()
        with closing(connect_db(self.database_path)) as db, db:
            db.executemany("INSERT INTO users VALUES (?)", [("client-a",), ("client-b",)])
            db.executemany(
                "INSERT INTO collection_sessions VALUES (?, ?, 'collecting', ?, NULL)",
                [("s-a", "client-a", NOW), ("s-b", "client-b", NOW)],
            )
            db.executemany(
                "INSERT INTO missions VALUES (?, ?, 'collecting', NULL, ?, NULL)",
                [("m-a", "client-a", NOW), ("m-b", "client-b", NOW)],
            )
            db.executemany(
                "INSERT INTO sensors (sensor_id, lat, lon, enabled) VALUES (?, 36, 127, 1)",
                [("sensor 01",), ("sensor 02",), ("sensor 31",), ("sensor 32",)],
            )
            db.execute(
                """INSERT INTO game_states
                   (client_id, growth, stage, temperature_state, co2_state, last_water_date)
                   VALUES ('client-a', 42, 'growing', 'high', 'normal', '2026-11-30')"""
            )
            db.execute("INSERT INTO nutrient_inventory VALUES ('client-a', 'basic', 3)")

    def rows(self, query):
        with closing(connect_db(self.database_path, existing_only=True)) as db:
            return db.execute(query).fetchall()

    def environment(self):
        return self.rows(
            "SELECT temperature_state, co2_state, environment_updated_at FROM game_states "
            "WHERE client_id = 'client-a'"
        )[0]

    def reading(self, sensor, temp, co2, measured_at=NOW):
        return {
            "sensorId": sensor, "measuredAt": measured_at,
            "temperatureC": temp, "co2Ppm": co2,
        }

    def post(self, batch, now, readings, *, client_id="client-a", session_id="s-a"):
        with patch("measurement_batches._utc_now", return_value=now):
            return self.client.post(
                f"/api/v1/collection/sessions/{session_id}/measurements",
                headers={"X-Client-Id": client_id},
                json={"batchId": batch, "measurements": readings, "completion": None},
            )

    def test_first_valid_batch_and_temperature_and_co2_boundaries(self):
        for index, (temp, co2, category) in enumerate([
            (14.99, 999, "low"),
            (15, 1000, "normal"),
            (29.99, 1999, "normal"),
            (30, 2000, "high"),
        ]):
            with self.subTest(temp=temp, co2=co2):
                now = f"2026-11-30T05:{index * 5:02d}:00Z"
                response = self.post(f"b{index}", now, [self.reading("sensor 01", temp, co2, now)])
                self.assertEqual(response.status_code, 200)
                self.assertEqual(self.environment(), (category, category, now))
        self.assertEqual(self.rows("SELECT growth, stage, last_water_date FROM game_states"),
                         [(42, "growing", "2026-11-30")])
        self.assertEqual(self.rows("SELECT grade, quantity FROM nutrient_inventory"), [("basic", 3)])

    def test_refresh_is_due_at_five_minutes_and_replays_do_not_refresh(self):
        first = self.post("first", NOW, [self.reading("sensor 01", 12, 900)])
        self.assertEqual(first.status_code, 200)
        early = "2026-11-30T05:04:59.999999Z"
        self.assertEqual(
            self.post("early", early, [self.reading("sensor 01", 35, 2100, early)]).status_code, 200
        )
        self.assertEqual(self.environment(), ("low", "low", NOW))

        boundary = "2026-11-30T05:05:00Z"
        readings = [self.reading("sensor 01", 35, 2100, boundary)]
        updated = self.post("boundary", boundary, readings)
        self.assertEqual(updated.status_code, 200)
        self.assertEqual(self.environment(), ("high", "high", boundary))

        later = "2026-11-30T05:12:00Z"
        replay = self.post("boundary", later, readings)
        self.assertEqual(replay.get_json(), updated.get_json())
        self.assertEqual(self.post("empty", later, []).status_code, 200)
        self.assertEqual(self.environment(), ("high", "high", boundary))

    def test_new_session_first_valid_batch_restarts_the_five_minute_interval(self):
        self.assertEqual(self.post("initial", NOW, [self.reading("sensor 01", 12, 900)]).status_code, 200)
        started = "2026-11-30T05:01:00Z"
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("UPDATE collection_sessions SET state = 'closed', closed_at = ? WHERE session_id = 's-a'",
                       (started,))
            db.execute("INSERT INTO collection_sessions VALUES ('s-new', 'client-a', 'collecting', ?, NULL)",
                       (started,))

        empty = self.post("empty", started, [], session_id="s-new")
        self.assertEqual(empty.status_code, 200)
        self.assertEqual(self.environment(), ("low", "low", NOW))

        first = "2026-11-30T05:02:00Z"
        response = self.post("first", first, [self.reading("sensor 02", 32, 2100, first)], session_id="s-new")
        self.assertEqual(response.status_code, 200)
        self.assertEqual(self.environment(), ("high", "high", first))

        early = "2026-11-30T05:06:59.999999Z"
        response = self.post("early", early, [self.reading("sensor 02", 20, 1200, early)], session_id="s-new")
        self.assertEqual(response.status_code, 200)
        self.assertEqual(self.environment(), ("high", "high", first))

        boundary = "2026-11-30T05:07:00Z"
        response = self.post("due", boundary, [self.reading("sensor 02", 20, 1200, boundary)], session_id="s-new")
        self.assertEqual(response.status_code, 200)
        self.assertEqual(self.environment(), ("normal", "normal", boundary))

    def test_each_sensor_contributes_only_its_latest_reading(self):
        recent = "2026-11-30T05:00:00.100000Z"
        earlier = "2026-11-30T05:00:00.010000Z"
        response = self.post("b1", recent, [
            self.reading("sensor 01", 30, 2500, recent),
            self.reading("sensor 01", 2, 100),
            self.reading("sensor 01", 2, 100, earlier),
            self.reading("sensor 02", 10, 1500),
        ])
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.get_json()["data"]["accepted"], 4)
        self.assertEqual(self.environment(), ("normal", "high", recent))

    def test_open_source_zero_temperature_keeps_latest_valid_temperature_and_uses_latest_co2(self):
        later = "2026-11-30T05:01:00Z"
        response = self.post("b1", later, [
            self.reading("sensor 31", 22, 500),
            self.reading("sensor 31", 0, 2500, later),
            self.reading("sensor 32", 0, 1500, later),
        ])
        self.assertEqual(response.status_code, 200)
        self.assertEqual(self.environment(), ("normal", "high", later))
        self.assertEqual(self.rows("SELECT COUNT(*) FROM measurements WHERE temperature_c = 0"), [(2,)])

    def test_missing_valid_temperature_retains_its_state(self):
        response = self.post("b1", NOW, [self.reading("sensor 32", 0, 0)])
        self.assertEqual(response.status_code, 200)
        self.assertEqual(self.environment(), ("high", "low", NOW))

    def test_future_and_legacy_out_of_range_readings_do_not_affect_environment(self):
        far_future = "2026-12-01T05:00:00Z"
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("INSERT INTO measurement_batches VALUES ('s-a', 'legacy', 1, 0, 'fixture', '{}')")
            db.execute(
                """INSERT INTO measurements
                   (session_id, batch_id, sensor_id, measured_at, temperature_c, co2_ppm)
                   VALUES ('s-a', 'legacy', 'sensor 01', ?, 35, 2500)""",
                (far_future,),
            )

        reported = self.post("current", NOW, [
            self.reading("sensor 01", 12, 800),
            self.reading("sensor 02", 40, 3000, "2026-11-30T05:01:00.000001Z"),
        ])
        self.assertEqual(reported.status_code, 200)
        self.assertEqual(reported.get_json()["data"]["rejectedMeasurements"][0]["reason"], "future_measured_at")
        self.assertEqual(self.environment(), ("low", "low", NOW))
        self.assertEqual(self.rows("SELECT measured_at FROM measurements ORDER BY measurement_id"),
                         [(far_future,), (NOW,)])

    def test_empty_and_invalid_measurements_leave_the_initial_state_unchanged(self):
        self.assertEqual(self.post("empty", NOW, []).status_code, 200)
        invalid = self.reading("sensor 01", 30, -1)
        self.assertEqual(self.post("invalid", NOW, [invalid]).status_code, 422)
        self.assertEqual(self.environment(), ("high", "normal", None))
        self.assertEqual(self.rows("SELECT * FROM measurements"), [])

    def test_aggregation_stays_in_current_session_and_skips_missing_game_states(self):
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("INSERT INTO collection_sessions VALUES ('old', 'client-a', 'closed', ?, ?)",
                       (NOW, NOW))
            db.execute("INSERT INTO measurement_batches VALUES ('old', 'b', 1, 0, 'fixture', '{}')")
            db.execute(
                """INSERT INTO measurements
                   (session_id, batch_id, sensor_id, measured_at, temperature_c, co2_ppm)
                   VALUES ('old', 'b', 'sensor 02', ?, 5, 200)""",
                (NOW,),
            )
        other = self.post("b1", NOW, [self.reading("sensor 02", 6, 300)],
                          client_id="client-b", session_id="s-b")
        self.assertEqual(other.status_code, 200)
        self.assertEqual(self.rows("SELECT client_id FROM game_states"), [("client-a",)])
        self.assertEqual(self.environment(), ("high", "normal", None))

        own = self.post("b1", NOW, [self.reading("sensor 01", 34, 2600)])
        self.assertEqual(own.status_code, 200)
        self.assertEqual(self.environment(), ("high", "high", NOW))
        self.assertEqual(self.rows("SELECT COUNT(*) FROM measurements"), [(3,)])

    def test_session_start_can_equal_previous_environment_update_time(self):
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("UPDATE game_states SET environment_updated_at = ? WHERE client_id = 'client-a'", (NOW,))
        response = self.post("first", NOW, [self.reading("sensor 01", 12, 800)])
        self.assertEqual(response.status_code, 200)
        self.assertEqual(self.environment(), ("low", "low", NOW))

    def test_failed_environment_write_rolls_back_the_batch(self):
        with closing(connect_db(self.database_path)) as db, db:
            db.executescript(
                """CREATE TRIGGER fail_environment BEFORE UPDATE ON game_states
                   BEGIN SELECT RAISE(ABORT, 'test failure'); END;"""
            )
        with self.assertLogs(app.logger):
            result = self.post("b1", NOW, [self.reading("sensor 01", 15, 1000)])
        self.assertEqual(result.status_code, 503)
        self.assertEqual(self.rows("SELECT * FROM measurements"), [])
        self.assertEqual(self.rows("SELECT * FROM measurement_batches"), [])
        self.assertEqual(self.rows("SELECT * FROM mission_sensors"), [])
        self.assertEqual(self.environment(), ("high", "normal", None))
