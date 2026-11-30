from contextlib import closing
from io import BytesIO
import json
from pathlib import Path
from tempfile import TemporaryDirectory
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
            db.execute("INSERT INTO sensors VALUES ('sensor 07', 'fixture-mac', 1, 2, 0)")
            db.execute("INSERT INTO sensors VALUES ('sensor 34', NULL, 3, 4, 1)")
        self.respond([self.row("opensrc1")])
        response = self.get_sensors()
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.get_json()["data"]["sensors"][0]["enabled"], False)
        self.assertEqual(self.stored_sensors(), [
            ("sensor 07", "fixture-mac", 36.6, 127.4, 0),
            ("sensor 34", None, 3.0, 4.0, 1),
        ])

    def test_upstream_errors_leave_existing_registrations_untouched(self):
        with closing(connect_db(self.database_path)) as db, db:
            db.execute("INSERT INTO sensors VALUES ('sensor 07', NULL, 1, 2, 1)")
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
