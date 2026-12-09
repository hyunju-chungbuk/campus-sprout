from contextlib import closing
from datetime import UTC, datetime, timedelta, timezone
from http.client import HTTPException
import json
import re
import sqlite3
from urllib.request import Request, urlopen
from uuid import uuid4

from flask import Blueprint, current_app, request

from game_state import ensure_game_state
from measurement_batches import BatchError, describe_rejections, parse_batch, submit_batch
from mission_queries import (
    find_current_mission,
    insert_collecting_mission,
    pin_mission_coordinates,
    read_sensor_catalog,
)


SENSOR_MAP_URL = "http://203.255.81.72:10021/sensor/api/map"
SENSOR_MAP_TIMEZONE = timezone(timedelta(hours=9))
OPEN_SOURCE_NAMES = {
    "opensrc1": "sensor 07",
    "opensrc2": "sensor 15",
    "opensrc3": "sensor 31",
    "opensrc4": "sensor 32",
    "opensrc5": "sensor 33",
}


def _official_name(value: object) -> str | None:
    if not isinstance(value, str):
        return None
    name = value.strip().lower()
    if name in OPEN_SOURCE_NAMES:
        return OPEN_SOURCE_NAMES[name]
    match = re.fullmatch(r"sensor\s+([0-9]{1,2})", name)
    if match is None:
        return None
    number = int(match[1])
    return f"sensor {number:02d}" if 1 <= number <= 34 else None


def _installation_coordinates(row: dict) -> tuple[float | None, float | None]:
    lat, lon = row.get("latitude"), row.get("longitude")
    if (
        type(lat) not in (int, float)
        or type(lon) not in (int, float)
        or not (-90 <= lat <= 90 and -180 <= lon <= 180)
    ):
        return None, None
    return float(lat), float(lon)


def _latest_installations(records: object) -> list[tuple[str, float | None, float | None, str]]:
    if not isinstance(records, list):
        raise ValueError("Sensor map must be a JSON array")

    latest = {}
    for row in records:
        if not isinstance(row, dict) or row.get("mode") not in ("direct", "mobile"):
            continue
        sensor_id = _official_name(row.get("sensor"))
        timestamp = row.get("time")
        if sensor_id is None or not isinstance(timestamp, str):
            continue
        try:
            # The public map uses English ctime strings. All rows are in KST.
            local_time = datetime.strptime(timestamp, "%a %b %d %H:%M:%S %Y")
            observed_at = local_time.replace(tzinfo=SENSOR_MAP_TIMEZONE).astimezone(UTC)
        except (ValueError, OverflowError):
            continue

        coordinates = _installation_coordinates(row)
        previous = latest.get(sensor_id)
        if previous is None or observed_at > previous[0]:
            latest[sensor_id] = observed_at, coordinates
        elif observed_at == previous[0] and coordinates != previous[1]:
            # Conflicting coordinates at the same time have no unambiguous installation.
            latest[sensor_id] = observed_at, (None, None)

    if records and not latest:
        raise ValueError("Sensor map contains no records with a recognized name and time")
    return [
        (sensor_id, *coordinates, observed_at.isoformat().replace("+00:00", "Z"))
        for sensor_id, (observed_at, coordinates) in latest.items()
    ]


def _fetch_installations() -> list[tuple[str, float | None, float | None, str]]:
    upstream_request = Request(SENSOR_MAP_URL, method="GET")
    with urlopen(upstream_request, timeout=5) as response:
        return _latest_installations(json.load(response))


def create_collection_blueprint(connect_db):
    collection = Blueprint("collection", __name__, url_prefix="/api/v1")

    @collection.get("/sensors")
    def list_sensors():
        client_id = request.headers.get("X-Client-Id", "").strip()
        if not client_id:
            return {"status": "ERROR", "message": "X-Client-Id 헤더가 필요합니다.", "data": None}, 400

        try:
            try:
                installations = _fetch_installations()
            except (OSError, HTTPException, ValueError):
                current_app.logger.warning("Public sensor map lookup failed", exc_info=True)
                installations = None
            with closing(connect_db(current_app.config["DATABASE_PATH"], existing_only=True)) as db, db:
                db.execute("BEGIN" if installations is None else "BEGIN IMMEDIATE")
                current = find_current_mission(db, client_id)
                mission_id = current[0] if current is not None and current[1] == "collecting" else None
                if installations is None:
                    rows = db.execute(
                        """SELECT sensors.sensor_id, pin.lat, pin.lon, sensors.enabled
                           FROM sensors LEFT JOIN mission_sensor_coordinates AS pin
                             ON pin.sensor_id = sensors.sensor_id AND pin.mission_id = ?
                             AND pin.lat BETWEEN -90 AND 90 AND pin.lon BETWEEN -180 AND 180
                           ORDER BY sensors.sensor_id""", (mission_id,),
                    ).fetchall()
                    if not any(lat is not None and lon is not None and enabled for _, lat, lon, enabled in rows):
                        return {"status": "ERROR", "message": "센서 목록을 조회하지 못했습니다.", "data": None}, 503
                else:
                    db.executemany(
                        """INSERT INTO sensors (sensor_id, lat, lon, map_observed_at, enabled)
                           VALUES (?, ?, ?, ?, 1)
                           ON CONFLICT(sensor_id) DO UPDATE SET
                               lat = excluded.lat, lon = excluded.lon, map_observed_at = excluded.map_observed_at
                           WHERE sensors.map_observed_at IS NULL
                              OR excluded.map_observed_at > sensors.map_observed_at""",
                        installations,
                    )
                    if mission_id is not None:
                        pin_mission_coordinates(db, mission_id)
                    rows = read_sensor_catalog(db, mission_id)
        except sqlite3.Error:
            current_app.logger.exception("Sensor list lookup failed")
            return {"status": "ERROR", "message": "센서 목록을 조회하지 못했습니다.", "data": None}, 503

        sensors = [
            {"sensorId": sensor_id, "lat": lat, "lon": lon, "enabled": bool(enabled)}
            for sensor_id, lat, lon, enabled in rows
        ]
        return {"status": "OK", "message": "성공", "data": {"sensors": sensors}}

    @collection.post("/collection/sessions")
    def start_session():
        client_id = request.headers.get("X-Client-Id", "").strip()
        if not client_id:
            return {"status": "ERROR", "message": "X-Client-Id 헤더가 필요합니다.", "data": None}, 400
        if request.get_json(silent=True) != {}:
            return {"status": "ERROR", "message": "본문은 빈 JSON 객체여야 합니다.", "data": None}, 400

        session_id = str(uuid4())
        try:
            with closing(connect_db(current_app.config["DATABASE_PATH"], existing_only=True)) as db, db:
                db.execute(
                    "INSERT INTO users (client_id) VALUES (?) ON CONFLICT(client_id) DO NOTHING",
                    (client_id,),
                )
                started_at = datetime.now(UTC).isoformat().replace("+00:00", "Z")
                created = db.execute(
                    """INSERT INTO collection_sessions (session_id, client_id, state, started_at)
                       VALUES (?, ?, 'collecting', ?)
                       ON CONFLICT(client_id) WHERE state = 'collecting' DO NOTHING""",
                    (session_id, client_id, started_at),
                ).rowcount
                if not created:
                    return {"status": "ERROR", "message": "이미 수집 중인 세션이 있습니다.", "data": None}, 409

                ensure_game_state(db, client_id)
                current = find_current_mission(db, client_id)
                if current is None:
                    mission_id = insert_collecting_mission(db, client_id, started_at)
                    pin_mission_coordinates(db, mission_id)
                elif current[1] == "collecting":
                    pin_mission_coordinates(db, current[0])
        except sqlite3.Error:
            current_app.logger.exception("Collection session creation failed")
            return {"status": "ERROR", "message": "수집 세션을 생성하지 못했습니다.", "data": None}, 503

        return {
            "status": "OK",
            "message": "성공",
            "data": {"sessionId": session_id, "state": "collecting"},
        }, 201

    @collection.post("/collection/sessions/<session_id>/measurements")
    def store_measurements(session_id):
        client_id = request.headers.get("X-Client-Id", "").strip()
        if not client_id:
            return {"status": "ERROR", "message": "X-Client-Id 헤더가 필요합니다.", "data": None}, 400

        try:
            payload = request.get_json(silent=True)
            batch_id, request_hash = parse_batch(payload)
            with closing(connect_db(current_app.config["DATABASE_PATH"], existing_only=True)) as db, db:
                db.execute("BEGIN IMMEDIATE")
                response = submit_batch(db, client_id, session_id, batch_id, request_hash, payload)
        except BatchError as error:
            data = None
            if error.rejected_measurements:
                data = {"rejectedMeasurements": describe_rejections(error.rejected_measurements, payload["measurements"])}
            return {"status": "ERROR", "message": str(error), "data": data}, error.status_code
        except sqlite3.Error:
            current_app.logger.exception("Measurement batch storage failed")
            return {"status": "ERROR", "message": "측정 배치를 저장하지 못했습니다.", "data": None}, 503

        return response

    @collection.post("/collection/sessions/<session_id>/close")
    def close_session(session_id):
        client_id = request.headers.get("X-Client-Id", "").strip()
        if not client_id:
            return {"status": "ERROR", "message": "X-Client-Id 헤더가 필요합니다.", "data": None}, 400
        if request.get_json(silent=True) != {}:
            return {"status": "ERROR", "message": "본문은 빈 JSON 객체여야 합니다.", "data": None}, 400

        try:
            with closing(connect_db(current_app.config["DATABASE_PATH"], existing_only=True)) as db, db:
                # Serialize closure with API-03 batch transactions.
                db.execute("BEGIN IMMEDIATE")
                closed_at = datetime.now(UTC).isoformat().replace("+00:00", "Z")
                updated = db.execute(
                    """UPDATE collection_sessions SET state = 'closed', closed_at = ?
                       WHERE session_id = ? AND client_id = ? AND state = 'collecting'""",
                    (closed_at, session_id, client_id),
                ).rowcount
                if not updated:
                    exists = db.execute(
                        "SELECT 1 FROM collection_sessions WHERE session_id = ? AND client_id = ?",
                        (session_id, client_id),
                    ).fetchone()
                    if exists is None:
                        return {"status": "ERROR", "message": "수집 세션을 찾을 수 없습니다.", "data": None}, 404
                    return {"status": "ERROR", "message": "이미 종료된 세션입니다.", "data": None}, 409
        except sqlite3.Error:
            current_app.logger.exception("Collection session closure failed")
            return {"status": "ERROR", "message": "수집 세션을 종료하지 못했습니다.", "data": None}, 503

        return {
            "status": "OK",
            "message": "성공",
            "data": {"sessionId": session_id, "state": "closed"},
        }

    return collection
