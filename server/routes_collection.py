from contextlib import closing
from datetime import UTC, datetime
from http.client import HTTPException
import json
import re
import sqlite3
from urllib.request import Request, urlopen
from uuid import uuid4

from flask import Blueprint, current_app, request

from measurement_batches import BatchError, parse_batch, submit_batch
from mission_queries import find_current_mission, insert_collecting_mission


SENSOR_MAP_URL = "http://203.255.81.72:10021/sensor/api/map"
INITIAL_PLANT_STAGE = "sprout"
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


def _latest_installations(records: object) -> list[tuple[str, float | None, float | None]]:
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
            observed_at = datetime.strptime(timestamp, "%a %b %d %H:%M:%S %Y")
        except ValueError:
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
    return [(sensor_id, *coordinates) for sensor_id, (_, coordinates) in latest.items()]


def _fetch_installations() -> list[tuple[str, float | None, float | None]]:
    upstream_request = Request(SENSOR_MAP_URL, method="GET")
    with urlopen(upstream_request, timeout=5) as response:
        return _latest_installations(json.load(response))


def create_collection_blueprint(connect_db):
    collection = Blueprint("collection", __name__, url_prefix="/api/v1")

    @collection.get("/sensors")
    def list_sensors():
        if not request.headers.get("X-Client-Id", "").strip():
            return {"status": "ERROR", "message": "X-Client-Id 헤더가 필요합니다.", "data": None}, 400

        try:
            installations = _fetch_installations()
            with closing(connect_db(current_app.config["DATABASE_PATH"], existing_only=True)) as db, db:
                db.executemany(
                    """INSERT INTO sensors (sensor_id, lat, lon, enabled) VALUES (?, ?, ?, 1)
                       ON CONFLICT(sensor_id) DO UPDATE SET lat = excluded.lat, lon = excluded.lon""",
                    installations,
                )
                rows = db.execute(
                    "SELECT sensor_id, lat, lon, enabled FROM sensors ORDER BY sensor_id"
                ).fetchall()
        except (OSError, HTTPException, ValueError, sqlite3.Error):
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
        started_at = datetime.now(UTC).isoformat(timespec="seconds").replace("+00:00", "Z")
        try:
            with closing(connect_db(current_app.config["DATABASE_PATH"], existing_only=True)) as db, db:
                registered = db.execute(
                    "INSERT INTO users (client_id) VALUES (?) ON CONFLICT(client_id) DO NOTHING",
                    (client_id,),
                ).rowcount
                created = db.execute(
                    """INSERT INTO collection_sessions (session_id, client_id, state, started_at)
                       VALUES (?, ?, 'collecting', ?)
                       ON CONFLICT(client_id) WHERE state = 'collecting' DO NOTHING""",
                    (session_id, client_id, started_at),
                ).rowcount
                if not created:
                    return {"status": "ERROR", "message": "이미 수집 중인 세션이 있습니다.", "data": None}, 409

                if registered:
                    db.execute(
                        """INSERT INTO game_states
                           (client_id, growth, stage, temperature_state, co2_state)
                           VALUES (?, 0, ?, 'normal', 'normal')""",
                        (client_id, INITIAL_PLANT_STAGE),
                    )
                    db.executemany(
                        "INSERT INTO nutrient_inventory (client_id, grade, quantity) VALUES (?, ?, 0)",
                        [(client_id, grade) for grade in ("basic", "advanced", "premium")],
                    )
                if find_current_mission(db, client_id) is None:
                    insert_collecting_mission(db, client_id, started_at)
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
            return {"status": "ERROR", "message": str(error), "data": None}, error.status_code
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
                closed_at = datetime.now(UTC).isoformat(timespec="seconds").replace("+00:00", "Z")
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
