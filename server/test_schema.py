from contextlib import closing
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from app import app, connect_db, init_db


NOW = "2026-11-30T00:00:00Z"


class SchemaTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.database_path = Path(directory.name) / "test.db"
        init_db(self.database_path)
        self.db = connect_db(self.database_path)
        self.addCleanup(self.db.close)

    def insert_users(self):
        self.db.executemany("INSERT INTO users VALUES (?)", [("client-a",), ("client-b",)])

    def insert_sensors(self):
        self.db.executemany(
            "INSERT INTO sensors (sensor_id, lat, lon, enabled) VALUES (?, ?, ?, 1)",
            [(f"sensor {index:02}", 36.625 + index / 1000, 127.45) for index in range(1, 7)],
        )

    def start_mission(self, mission_id, client_id="client-a"):
        self.db.execute(
            """INSERT INTO missions (mission_id, client_id, state, started_at)
               VALUES (?, ?, 'collecting', ?)""",
            (mission_id, client_id, NOW),
        )

    def add_candidate(self, mission_id, sensor_id, order, selected=0):
        self.db.execute(
            "INSERT INTO mission_sensors VALUES (?, ?, ?, ?, ?)",
            (mission_id, sensor_id, order, NOW, selected),
        )

    def complete_mission(self, mission_id, distance):
        self.db.execute(
            """UPDATE missions SET state = 'completed', average_distance_m = ?, completed_at = ?
               WHERE mission_id = ?""",
            (distance, NOW, mission_id),
        )

    def test_initialization_creates_all_erd_tables_with_integrity_checks(self):
        tables = self.db.execute("SELECT name FROM sqlite_schema WHERE type = 'table'").fetchall()
        self.assertEqual(
            {row[0] for row in tables},
            {
                "users", "sensors", "collection_sessions", "measurement_batches",
                "measurements", "missions", "mission_sensors", "rewards",
                "game_states", "nutrient_inventory", "mission_sensor_coordinates",
            },
        )
        self.assertEqual(self.db.execute("PRAGMA foreign_keys").fetchone(), (1,))
        self.assertEqual(self.db.execute("PRAGMA foreign_key_check").fetchall(), [])
        self.assertEqual(self.db.execute("PRAGMA quick_check").fetchone(), ("ok",))

    def test_reinitialization_preserves_existing_rows(self):
        self.insert_users()
        self.insert_sensors()
        self.start_mission("mission")
        self.add_candidate("mission", "sensor 01", 1)
        self.db.execute(
            """INSERT INTO game_states (client_id, growth, stage, temperature_state, co2_state)
               VALUES ('client-a', 42, 'growing', 'normal', 'high')"""
        )
        self.db.execute("INSERT INTO nutrient_inventory VALUES ('client-a', 'basic', 3)")
        self.db.execute("INSERT INTO collection_sessions VALUES ('s1', 'client-a', 'collecting', ?, NULL)", (NOW,))
        self.db.execute(
            "INSERT INTO measurement_batches VALUES ('s1', 'b1', 1, 0, 'hash', ?)",
            ('{"status":"OK"}',),
        )
        self.db.execute(
            """INSERT INTO measurements (session_id, batch_id, sensor_id, measured_at, temperature_c, co2_ppm)
               VALUES ('s1', 'b1', 'sensor 01', ?, 25.1, 710)""",
            (NOW,),
        )
        self.db.commit()

        self.db.execute("ALTER TABLE sensors DROP COLUMN map_observed_at")
        self.db.execute("DROP TABLE mission_sensor_coordinates")
        self.db.commit()
        init_db(self.database_path)
        init_db(self.database_path)
        with closing(connect_db(self.database_path, existing_only=True)) as reopened:
            self.assertEqual(reopened.execute(
                "SELECT sensor_id, lat, lon, map_observed_at FROM sensors WHERE sensor_id = 'sensor 01'"
            ).fetchone(), ("sensor 01", 36.625 + 1 / 1000, 127.45, None))
            self.assertEqual(reopened.execute("SELECT sensor_id FROM mission_sensors").fetchall(),
                             [("sensor 01",)])
            self.assertEqual(reopened.execute("SELECT co2_ppm FROM measurements").fetchall(), [(710,)])
            self.assertEqual(reopened.execute(
                "SELECT client_id, growth, stage FROM game_states ORDER BY client_id"
            ).fetchall(), [("client-a", 42, "growing"), ("client-b", 0, "sprout")])
            self.assertEqual(reopened.execute(
                "SELECT client_id, grade, quantity FROM nutrient_inventory ORDER BY client_id, grade"
            ).fetchall(), [
                ("client-a", "advanced", 0), ("client-a", "basic", 3), ("client-a", "premium", 0),
                ("client-b", "advanced", 0), ("client-b", "basic", 0), ("client-b", "premium", 0),
            ])
            self.assertEqual(reopened.execute(
                "SELECT COUNT(*) FROM mission_sensor_coordinates WHERE mission_id = 'mission'"
            ).fetchone(), (6,))
            self.assertEqual(reopened.execute("PRAGMA foreign_key_check").fetchall(), [])

    def test_sensor_names_coordinates_and_flags(self):
        self.db.execute("INSERT INTO sensors (sensor_id, enabled) VALUES ('sensor 34', 1)")
        for name, latitude, longitude, enabled in [
            ("sensor 35", 0, 0, 1), ("sensor 2", 0, 0, 1), ("sensor 01", 91, 0, 1),
            ("sensor 01", 0, -181, 1), ("sensor 01", 0, 0, 2),
        ]:
            with self.subTest(name=name, latitude=latitude, longitude=longitude, enabled=enabled):
                with self.assertRaises(sqlite3.IntegrityError):
                    self.db.execute(
                        "INSERT INTO sensors (sensor_id, lat, lon, enabled) VALUES (?, ?, ?, ?)",
                        (name, latitude, longitude, enabled),
                    )

    def test_only_one_open_collection_session_per_user(self):
        self.insert_users()
        start = """INSERT INTO collection_sessions (session_id, client_id, state, started_at)
                   VALUES (?, ?, 'collecting', ?)"""
        self.db.execute(start, ("s1", "client-a", NOW))
        self.db.execute(start, ("s2", "client-b", NOW))
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.execute(start, ("s3", "client-a", NOW))
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.execute(start, ("s4", "unknown-client", NOW))
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.execute("UPDATE collection_sessions SET state = 'closed' WHERE session_id = 's1'")
        self.db.execute(
            "UPDATE collection_sessions SET state = 'closed', closed_at = ? WHERE session_id = 's1'",
            (NOW,),
        )
        self.db.execute(start, ("s3", "client-a", NOW))

    def test_batches_measurements_and_composite_foreign_key(self):
        self.insert_users()
        self.insert_sensors()
        self.db.executemany(
            "INSERT INTO collection_sessions VALUES (?, ?, 'collecting', ?, NULL)",
            [("s1", "client-a", NOW), ("s2", "client-b", NOW)],
        )
        batch = "INSERT INTO measurement_batches VALUES (?, ?, ?, 0, 'hash', ?)"
        self.db.execute(batch, ("s1", "b1", 1, '{"status":"OK"}'))
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.execute(batch, ("s1", "b1", 1, '{"status":"OK"}'))
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.execute(batch, ("s1", "b2", -1, "{}"))
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.execute(batch, ("s1", "b2", 0, "bad JSON"))

        measurement = """INSERT INTO measurements
            (session_id, batch_id, sensor_id, measured_at, temperature_c, co2_ppm)
            VALUES (?, 'b1', ?, ?, 25.1, ?)"""
        self.db.execute(measurement, ("s1", "sensor 01", NOW, 710))
        for values in [
            ("s1", "sensor 01", NOW, 710), ("s2", "sensor 01", NOW, 710),
            ("s1", "sensor 09", NOW, 710), ("s1", "sensor 02", NOW, -1),
        ]:
            with self.subTest(values=values), self.assertRaises(sqlite3.IntegrityError):
                self.db.execute(measurement, values)
        self.db.execute(batch, ("s2", "b1", 1, "{}"))
        self.db.execute(measurement, ("s2", "sensor 01", NOW, 710))
        self.assertEqual(
            self.db.execute("SELECT typeof(temperature_c), typeof(co2_ppm), rssi FROM measurements")
            .fetchall(),
            [("real", "integer", None), ("real", "integer", None)],
        )

    def test_mission_requires_five_distinct_selected_sensors_with_coordinates(self):
        self.insert_users()
        self.insert_sensors()
        self.start_mission("m1")
        with self.assertRaises(sqlite3.IntegrityError):
            self.start_mission("m2")
        for index in range(1, 5):
            self.add_candidate("m1", f"sensor {index:02}", index, 1)
        self.add_candidate("m1", "sensor 05", 5)
        with self.assertRaises(sqlite3.IntegrityError):
            self.add_candidate("m1", "sensor 05", 6)
        with self.assertRaises(sqlite3.IntegrityError):
            self.add_candidate("m1", "sensor 06", 5)
        with self.assertRaises(sqlite3.IntegrityError):
            self.complete_mission("m1", 85)
        self.db.execute("UPDATE mission_sensors SET selected = 1 WHERE sensor_id = 'sensor 05'")
        self.db.execute("UPDATE sensors SET lon = NULL WHERE sensor_id = 'sensor 05'")
        with self.assertRaises(sqlite3.IntegrityError):
            self.complete_mission("m1", 85)
        self.db.execute("UPDATE sensors SET lon = 127.45 WHERE sensor_id = 'sensor 05'")
        self.complete_mission("m1", 85)
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.execute("DELETE FROM mission_sensors WHERE mission_id = 'm1'")
        self.start_mission("m2")
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.execute("UPDATE OR REPLACE missions SET mission_id = 'm1' WHERE mission_id = 'm2'")
        self.add_candidate("m2", "sensor 01", 1)
        self.assertEqual(self.db.execute("SELECT COUNT(*) FROM mission_sensors").fetchone(), (6,))

    def test_rewards_are_once_per_completed_mission_and_match_distance_thresholds(self):
        self.insert_users()
        self.insert_sensors()
        for index, (distance, grade) in enumerate(
            [(49.99, "basic"), (50, "advanced"), (99.99, "advanced"), (100, "premium")]
        ):
            with self.subTest(distance=distance):
                mission_id = f"m{index}"
                self.start_mission(mission_id)
                for sensor in range(1, 6):
                    self.add_candidate(mission_id, f"sensor {sensor:02}", sensor, 1)
                with self.assertRaises(sqlite3.IntegrityError):
                    self.db.execute("INSERT INTO rewards VALUES (?, ?, 1, ?)", (mission_id, grade, NOW))
                self.complete_mission(mission_id, distance)
                wrong_grade = "premium" if grade != "premium" else "basic"
                with self.assertRaises(sqlite3.IntegrityError):
                    self.db.execute("INSERT INTO rewards VALUES (?, ?, 1, ?)", (mission_id, wrong_grade, NOW))
                with self.assertRaises(sqlite3.IntegrityError):
                    self.db.execute("INSERT INTO rewards VALUES (?, ?, 2, ?)", (mission_id, grade, NOW))
                self.db.execute("INSERT INTO rewards VALUES (?, ?, 1, ?)", (mission_id, grade, NOW))
                with self.assertRaises(sqlite3.IntegrityError):
                    self.db.execute("INSERT OR REPLACE INTO rewards VALUES (?, ?, 1, ?)", (mission_id, grade, NOW))
                with self.assertRaises(sqlite3.IntegrityError):
                    self.db.execute("UPDATE rewards SET granted_at = ? WHERE mission_id = ?", (NOW, mission_id))

    def test_home_state_and_inventory_constraints(self):
        self.insert_users()
        state = """INSERT INTO game_states
            (client_id, growth, stage, temperature_state, co2_state)
            VALUES ('client-a', ?, 'growing', ?, 'high')"""
        for growth, temperature in [(-1, "normal"), (101, "normal"), (42, "unknown")]:
            with self.subTest(growth=growth, temperature=temperature), self.assertRaises(sqlite3.IntegrityError):
                self.db.execute(state, (growth, temperature))
        self.db.execute(state, (42, "normal"))
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.execute(state, (43, "normal"))

        inventory = "INSERT INTO nutrient_inventory VALUES (?, ?, ?)"
        self.db.execute(inventory, ("client-a", "basic", 3))
        self.db.execute(inventory, ("client-b", "basic", 0))
        for values in [("client-a", "basic", 4), ("client-a", "advanced", -1),
                       ("client-a", "unknown", 1), ("unknown-client", "basic", 1)]:
            with self.subTest(values=values), self.assertRaises(sqlite3.IntegrityError):
                self.db.execute(inventory, values)

    def test_health_keeps_existing_contract_and_does_not_recreate_missing_database(self):
        with patch.dict(app.config, {"DATABASE_PATH": self.database_path}):
            response = app.test_client().get("/health")
            self.assertEqual(response.status_code, 200)
            self.assertEqual(response.get_json(), {"status": "ok"})

        missing = self.database_path.with_name("missing.db")
        with patch.dict(app.config, {"DATABASE_PATH": missing}), self.assertLogs(app.logger):
            response = app.test_client().get("/health")
            self.assertEqual(response.status_code, 503)
            self.assertEqual(response.get_json(), {"status": "unhealthy"})
        self.assertFalse(missing.exists())
