from contextlib import closing
import sqlite3

from flask import Blueprint, current_app, request

from game_state import GameStateError, NUTRIENT_GRADES, ensure_game_state, korean_today, use_nutrient, water_plant


def _error(message, status):
    return {"status": "ERROR", "message": message, "data": None}, status


def _client_id():
    client_id = request.headers.get("X-Client-Id", "").strip()
    return client_id or None


def create_game_blueprint(connect_db):
    game = Blueprint("game", __name__, url_prefix="/api/v1/game")

    @game.get("/state")
    def get_game_state():
        client_id = _client_id()
        if client_id is None:
            return _error("X-Client-Id 헤더가 필요합니다.", 400)

        state_query = """SELECT growth, stage, temperature_state, co2_state, last_water_date
                         FROM game_states WHERE client_id = ?"""
        try:
            with closing(connect_db(current_app.config["DATABASE_PATH"], existing_only=True)) as db, db:
                db.execute("BEGIN")
                row = db.execute(state_query, (client_id,)).fetchone()
                if row is None:
                    # Release the read snapshot before taking the write lock used by collection start.
                    db.rollback()
                    db.execute("BEGIN IMMEDIATE")
                    db.execute(
                        "INSERT INTO users (client_id) VALUES (?) ON CONFLICT(client_id) DO NOTHING",
                        (client_id,),
                    )
                    ensure_game_state(db, client_id)
                    row = db.execute(state_query, (client_id,)).fetchone()
                    if row is None:
                        raise sqlite3.IntegrityError("Game state initialization did not create a row")
                inventory = dict(db.execute(
                    "SELECT grade, quantity FROM nutrient_inventory WHERE client_id = ?",
                    (client_id,),
                ).fetchall())
        except sqlite3.Error:
            current_app.logger.exception("Game state lookup failed")
            return _error("게임 상태를 조회하지 못했습니다.", 503)

        growth, stage, temperature_state, co2_state, last_water_date = row
        data = {
            "growth": growth,
            "stage": stage,
            "environment": {
                "temperature": temperature_state,
                "co2": co2_state,
            },
            "nutrients": {grade: inventory.get(grade, 0) for grade in NUTRIENT_GRADES},
            "waterAvailable": last_water_date != korean_today(),
        }
        return {"status": "OK", "message": "성공", "data": data}

    @game.post("/water")
    def water():
        client_id = _client_id()
        if client_id is None:
            return _error("X-Client-Id 헤더가 필요합니다.", 400)
        if request.get_json(silent=True) != {}:
            return _error("본문은 빈 JSON 객체여야 합니다.", 400)

        try:
            with closing(connect_db(current_app.config["DATABASE_PATH"], existing_only=True)) as db, db:
                db.execute("BEGIN IMMEDIATE")
                data = water_plant(db, client_id)
        except GameStateError as error:
            return _error(str(error), error.status_code)
        except sqlite3.Error:
            current_app.logger.exception("Plant watering failed")
            return _error("물을 주지 못했습니다.", 503)

        return {"status": "OK", "message": "성공", "data": data}

    @game.post("/nutrients")
    def nutrients():
        client_id = _client_id()
        if client_id is None:
            return _error("X-Client-Id 헤더가 필요합니다.", 400)
        payload = request.get_json(silent=True)
        if not isinstance(payload, dict) or set(payload) != {"grade"}:
            return _error("grade 필드가 필요합니다.", 400)
        grade = payload["grade"]
        if not isinstance(grade, str) or grade not in NUTRIENT_GRADES:
            return _error("허용되지 않은 영양제 등급입니다.", 400)

        try:
            with closing(connect_db(current_app.config["DATABASE_PATH"], existing_only=True)) as db, db:
                db.execute("BEGIN IMMEDIATE")
                data = use_nutrient(db, client_id, grade)
        except GameStateError as error:
            return _error(str(error), error.status_code)
        except sqlite3.Error:
            current_app.logger.exception("Nutrient use failed")
            return _error("영양제를 사용하지 못했습니다.", 503)

        return {"status": "OK", "message": "성공", "data": data}

    return game
