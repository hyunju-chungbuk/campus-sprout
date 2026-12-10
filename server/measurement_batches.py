from datetime import UTC, datetime, timedelta
from hashlib import sha256
from itertools import combinations
import json
from math import asin, cos, fsum, isclose, pi, radians, sin, sqrt
import re

from environment import refresh_environment
from mission_queries import GOAL, find_current_mission, pin_mission_coordinates, read_sensor_catalog


PAIR_COUNT = GOAL * (GOAL - 1) // 2
EARTH_RADIUS_METERS = 6_371_008.8
DISTANCE_TOLERANCE_METERS = 0.01
MAXIMUM_DISTANCE_ROUNDOFF_METERS = 1e-6
MAX_FUTURE_MEASUREMENT_OFFSET = timedelta(seconds=60)
REQUIRED_MEASUREMENT_FIELDS = {"sensorId", "measuredAt", "temperatureC", "co2Ppm"}
MEASUREMENT_FIELDS = REQUIRED_MEASUREMENT_FIELDS | {"rssi"}
UTC_TIMESTAMP = re.compile(
    r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}"
    r"(?:\.[0-9]{1,6})?(?:Z|\+00:00)"
)


class BatchError(Exception):
    def __init__(self, status_code, message, rejected_measurements=()):
        super().__init__(message)
        self.status_code = status_code
        self.rejected_measurements = rejected_measurements


def parse_batch(payload):
    if not isinstance(payload, dict) or set(payload) != {"batchId", "measurements", "completion"}:
        raise BatchError(400, "batchId, measurements, completion 필드가 필요합니다.")
    batch_id = payload["batchId"]
    if (
        not isinstance(batch_id, str)
        or not batch_id.strip()
        or not isinstance(payload["measurements"], list)
        or (payload["completion"] is not None and not isinstance(payload["completion"], dict))
    ):
        raise BatchError(400, "배치 요청 형식이 잘못되었습니다.")
    try:
        canonical = json.dumps(payload, sort_keys=True, separators=(",", ":"), allow_nan=False)
    except ValueError as error:
        raise BatchError(400, "JSON 숫자 형식이 잘못되었습니다.") from error
    return batch_id, sha256(canonical.encode("utf-8")).hexdigest()


def _utc_now():
    return datetime.now(UTC).isoformat().replace("+00:00", "Z")


def _measurement(row, sensors, earliest, latest):
    if not isinstance(row, dict) or not REQUIRED_MEASUREMENT_FIELDS <= row.keys() <= MEASUREMENT_FIELDS:
        return None, "invalid_measurement"

    sensor_id = row["sensorId"]
    if not isinstance(sensor_id, str) or not sensor_id.strip():
        return None, "invalid_measurement"
    if sensor_id not in sensors:
        return None, "unregistered_sensor"
    if not sensors[sensor_id][2]:
        return None, "disabled_sensor"

    timestamp, temp, co2, rssi = row["measuredAt"], row["temperatureC"], row["co2Ppm"], row.get("rssi")
    if (
        not isinstance(timestamp, str)
        or not UTC_TIMESTAMP.fullmatch(timestamp)
        or type(temp) not in (int, float)
        or not -327.68 <= temp <= 327.67
        or type(co2) is not int
        or not 0 <= co2 <= 65535
        or (rssi is not None and (type(rssi) is not int or not -(2**63) <= rssi < 2**63))
    ):
        return None, "invalid_measurement"
    try:
        measured_at = datetime.fromisoformat(timestamp)
    except ValueError:
        return None, "invalid_measurement"
    if measured_at < earliest:
        return None, "before_collection_start"
    if measured_at > latest:
        return None, "future_measured_at"
    return (sensor_id, measured_at.isoformat().replace("+00:00", "Z"), temp, co2, rssi), None


def _already_observed(db, client_id, sensor_id, measured_at):
    # The enclosing write transaction serializes this check with measurement inserts.
    return db.execute(
        """SELECT 1 FROM measurements
           JOIN collection_sessions USING (session_id)
           WHERE measurements.sensor_id = ? AND measurements.measured_at = ?
             AND collection_sessions.client_id = ?
           LIMIT 1""",
        (sensor_id, measured_at, client_id),
    ).fetchone() is not None


def _read_measurements(db, client_id, rows, sensors, earliest, latest):
    accepted = {}
    rejected = []
    for index, row in enumerate(rows):
        reading, reason = _measurement(row, sensors, earliest, latest)
        if reading is not None:
            key = reading[:2]
            if key not in accepted and not _already_observed(db, client_id, *key):
                accepted[key] = reading
                continue
            reason = "duplicate_observation"

        rejected.append({"index": index, "reason": reason})

    if rows and not accepted:
        if any(row["reason"] == "unregistered_sensor" for row in rejected):
            raise BatchError(404, "등록된 센서를 찾을 수 없습니다.", rejected)
        raise BatchError(422, "유효한 측정값이 없습니다.", rejected)
    return list(accepted.values()), rejected


def describe_rejections(rejections, measurements):
    # The response can echo a rejected reading without storing it in the batch ledger.
    described = []
    for rejection in rejections:
        row = measurements[rejection["index"]]
        measurement = None
        if isinstance(row, dict):
            measurement = {
                field: value for field, value in row.items()
                if field in MEASUREMENT_FIELDS and (value is None or type(value) in (str, int, float, bool))
            }
        described.append({**rejection, "measurement": measurement})
    return described


def _with_rejection_details(response, measurements):
    data = response.get("data")
    if data and data.get("rejectedMeasurements"):
        data["rejectedMeasurements"] = describe_rejections(data["rejectedMeasurements"], measurements)
    return response


def _average_distance(sensor_ids, distances):
    return fsum(distances[pair] for pair in combinations(sensor_ids, 2)) / PAIR_COUNT


def _haversine(first, second):
    lat1, lon1 = map(radians, first)
    lat2, lon2 = map(radians, second)
    a = sin((lat2 - lat1) / 2) ** 2 + cos(lat1) * cos(lat2) * sin((lon2 - lon1) / 2) ** 2
    return 2 * EARTH_RADIUS_METERS * asin(sqrt(min(1, max(0, a))))


def _grade(distance):
    if distance < 50:
        return "basic"
    if distance < 100:
        return "advanced"
    return "premium"


def _validate_selection(completion, candidates, sensors):
    if set(completion) != {"sensorIds", "averageDistanceMeters"}:
        raise BatchError(422, "완료 요청에 센서 목록과 평균 거리가 필요합니다.")
    ids = completion["sensorIds"]
    declared = completion["averageDistanceMeters"]
    if (
        not isinstance(ids, list)
        or len(ids) != GOAL
        or any(not isinstance(sensor_id, str) for sensor_id in ids)
        or len(set(ids)) != GOAL
        or type(declared) not in (int, float)
        or not 0 <= declared <= EARTH_RADIUS_METERS * pi
    ):
        raise BatchError(422, "서로 다른 센서 5개와 유효한 평균 거리가 필요합니다.")
    if any(sensor_id not in sensors for sensor_id in ids):
        raise BatchError(404, "등록된 센서를 찾을 수 없습니다.")

    eligible = sorted(
        sensor_id for sensor_id in candidates
        if sensors[sensor_id][2] and None not in sensors[sensor_id][:2]
    )
    if not set(ids).issubset(eligible):
        raise BatchError(422, "설치 좌표가 확인된 미션 후보 센서만 선택할 수 있습니다.")

    distances = {
        (first, second): _haversine(sensors[first][:2], sensors[second][:2])
        for first, second in combinations(eligible, 2)
    }
    average = _average_distance(sorted(ids), distances)
    if not average - DISTANCE_TOLERANCE_METERS <= declared <= average + DISTANCE_TOLERANCE_METERS:
        raise BatchError(422, "제출한 평균 거리가 서버 계산과 일치하지 않습니다.")
    maximum = max(_average_distance(group, distances) for group in combinations(eligible, GOAL))
    if not isclose(average, maximum, rel_tol=0, abs_tol=MAXIMUM_DISTANCE_ROUNDOFF_METERS):
        raise BatchError(422, "최대 평균 거리 조합을 선택해야 합니다.")
    return ids, average


def _grant_reward(db, mission_id, client_id, sensor_ids, average, now):
    db.execute("UPDATE mission_sensors SET selected = 0 WHERE mission_id = ? AND selected = 1", (mission_id,))
    db.executemany(
        "UPDATE mission_sensors SET selected = 1 WHERE mission_id = ? AND sensor_id = ?",
        [(mission_id, sensor_id) for sensor_id in sensor_ids],
    )
    db.execute(
        """UPDATE missions SET state = 'completed', average_distance_m = ?, completed_at = ?
           WHERE mission_id = ?""",
        (average, now, mission_id),
    )
    grade = _grade(average)
    db.execute("INSERT INTO rewards VALUES (?, ?, 1, ?)", (mission_id, grade, now))
    db.execute(
        """INSERT INTO nutrient_inventory (client_id, grade, quantity) VALUES (?, ?, 1)
           ON CONFLICT(client_id, grade) DO UPDATE SET quantity = quantity + 1""",
        (client_id, grade),
    )
    return {"grade": grade, "quantity": 1}


def _record_candidates(db, mission_id, readings, sensors, candidates, now):
    order = max(candidates.values(), default=0)
    for sensor_id, *_ in readings:
        if sensor_id in candidates or None in sensors[sensor_id][:2]:
            continue
        order += 1
        db.execute(
            """INSERT INTO mission_sensors (mission_id, sensor_id, accepted_order, accepted_at)
               VALUES (?, ?, ?, ?)""",
            (mission_id, sensor_id, order, now),
        )
        candidates[sensor_id] = order


def submit_batch(db, client_id, session_id, batch_id, request_hash, payload):
    session = db.execute(
        "SELECT state, started_at FROM collection_sessions WHERE session_id = ? AND client_id = ?",
        (session_id, client_id),
    ).fetchone()
    if session is None:
        raise BatchError(404, "수집 세션을 찾을 수 없습니다.")

    replay = db.execute(
        "SELECT request_hash, response_json FROM measurement_batches WHERE session_id = ? AND batch_id = ?",
        (session_id, batch_id),
    ).fetchone()
    if replay is not None:
        if replay[0] != request_hash:
            raise BatchError(409, "같은 배치 ID에 다른 요청 내용이 이미 저장되어 있습니다.")
        return _with_rejection_details(json.loads(replay[1]), payload["measurements"])

    if session[0] != "collecting":
        raise BatchError(409, "종료된 세션입니다.")

    mission = find_current_mission(db, client_id)
    if mission is None:
        raise BatchError(409, "수집을 연결할 미션이 없습니다.")
    mission_id, state, _, mission_started_at = mission
    completion = payload["completion"]
    if state == "completed" and completion is not None:
        raise BatchError(409, "이미 완료된 미션입니다.")

    try:
        session_started_at = datetime.fromisoformat(session[1])
        earliest = max(session_started_at, datetime.fromisoformat(mission_started_at))
        if earliest.tzinfo is None:
            raise ValueError("Collection timestamps must have a timezone")
    except (TypeError, ValueError) as error:
        raise BatchError(503, "수집 시작 시각을 확인하지 못했습니다.") from error
    if state == "collecting":
        pin_mission_coordinates(db, mission_id)
    sensors = {
        sensor_id: (lat, lon, enabled)
        for sensor_id, lat, lon, enabled in read_sensor_catalog(db, mission_id)
    }
    now = _utc_now()
    latest = datetime.fromisoformat(now) + MAX_FUTURE_MEASUREMENT_OFFSET
    readings, rejected = _read_measurements(db, client_id, payload["measurements"], sensors, earliest, latest)
    candidates = dict(db.execute(
        "SELECT sensor_id, accepted_order FROM mission_sensors WHERE mission_id = ?",
        (mission_id,),
    ))
    if state == "collecting":
        _record_candidates(db, mission_id, readings, sensors, candidates, now)

    if completion is None:
        data = {
            "accepted": len(readings), "rejected": len(rejected), "missionId": mission_id,
            "distinctCount": GOAL if state == "completed" else len(candidates),
            "goal": GOAL, "reward": None,
        }
    else:
        try:
            ids, average = _validate_selection(completion, candidates, sensors)
        except BatchError as error:
            error.rejected_measurements = rejected
            raise
        reward = _grant_reward(db, mission_id, client_id, ids, average, now)
        data = {
            "missionId": mission_id, "sensorIds": ids, "distinctCount": GOAL, "goal": GOAL,
            "state": "completed", "averageDistanceMeters": average, "reward": reward,
        }

    if rejected:
        data["rejectedMeasurements"] = rejected
    response = {"status": "OK", "message": "성공", "data": data}
    db.execute(
        """INSERT INTO measurement_batches (session_id, batch_id, accepted, rejected, request_hash, response_json)
           VALUES (?, ?, ?, ?, ?, ?)""",
        (session_id, batch_id, len(readings), len(rejected), request_hash, json.dumps(response)),
    )
    db.executemany(
        """INSERT INTO measurements (session_id, batch_id, sensor_id, measured_at, temperature_c, co2_ppm, rssi)
           VALUES (?, ?, ?, ?, ?, ?, ?)""",
        [(session_id, batch_id, *reading) for reading in readings],
    )
    if readings and state == "collecting":
        refresh_environment(db, client_id, session_id, session_started_at, batch_id, now, latest)
    return _with_rejection_details(response, payload["measurements"])
