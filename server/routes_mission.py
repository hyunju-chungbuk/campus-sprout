from contextlib import closing
import sqlite3

from flask import Blueprint, current_app, request

from mission_queries import GOAL, find_current_mission


def create_mission_blueprint(connect_db):
    mission = Blueprint("mission", __name__, url_prefix="/api/v1/mission")

    @mission.get("/current")
    def current_mission():
        client_id = request.headers.get("X-Client-Id", "").strip()
        if not client_id:
            return {"status": "ERROR", "message": "X-Client-Id 헤더가 필요합니다.", "data": None}, 400

        try:
            with closing(connect_db(current_app.config["DATABASE_PATH"], existing_only=True)) as db, db:
                # Keep mission state, sensor IDs and reward on the same read snapshot.
                db.execute("BEGIN")
                current = find_current_mission(db, client_id)
                if current is None:
                    return {"status": "ERROR", "message": "현재 미션이 없습니다.", "data": None}, 404

                mission_id, state, average_distance = current
                completed = state == "completed"
                sensor_ids = [
                    sensor_id for (sensor_id,) in db.execute(
                        """SELECT sensor_id FROM mission_sensors
                           WHERE mission_id = ? AND (? = 0 OR selected = 1)
                           ORDER BY accepted_order""",
                        (mission_id, completed),
                    )
                ]
                reward = None
                if completed:
                    stored_reward = db.execute(
                        "SELECT grade, quantity FROM rewards WHERE mission_id = ?", (mission_id,)
                    ).fetchone()
                    if len(sensor_ids) != GOAL or average_distance is None or stored_reward is None:
                        current_app.logger.error("Completed mission has an incomplete stored result")
                        return {"status": "ERROR", "message": "미션을 조회하지 못했습니다.", "data": None}, 503
                    reward = {"grade": stored_reward[0], "quantity": stored_reward[1]}
        except sqlite3.Error:
            current_app.logger.exception("Current mission lookup failed")
            return {"status": "ERROR", "message": "미션을 조회하지 못했습니다.", "data": None}, 503

        return {
            "status": "OK",
            "message": "성공",
            "data": {
                "missionId": mission_id,
                "sensorIds": sensor_ids,
                "distinctCount": len(sensor_ids),
                "goal": GOAL,
                "state": state,
                "averageDistanceMeters": average_distance,
                "reward": reward,
            },
        }

    return mission
