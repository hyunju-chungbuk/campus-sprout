from datetime import datetime, timedelta, timezone
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError


NUTRIENT_GROWTH = {
    "basic": 10,
    "advanced": 20,
    "premium": 30,
}
NUTRIENT_GRADES = tuple(NUTRIENT_GROWTH)

try:
    KOREA_TIMEZONE = ZoneInfo("Asia/Seoul")
except ZoneInfoNotFoundError:
    # Windows can run the Flask requirements without a system timezone database.
    KOREA_TIMEZONE = timezone(timedelta(hours=9))


class GameStateError(Exception):
    def __init__(self, status_code, message):
        super().__init__(message)
        self.status_code = status_code


def korean_today():
    """Return today's date in the Korean calendar timezone."""
    return datetime.now(KOREA_TIMEZONE).date().isoformat()


def stage_for_growth(growth):
    if growth < 30:
        return "sprout"
    if growth < 80:
        return "growing"
    return "flowering"


def ensure_game_state(db, client_id=None):
    """Fill missing game rows for one user or all registered users."""
    user_filter = "WHERE 1" if client_id is None else "WHERE users.client_id = ?"
    parameters = () if client_id is None else (client_id,)
    db.execute(
        f"""INSERT INTO game_states (client_id, growth, stage, temperature_state, co2_state)
            SELECT client_id, 0, 'sprout', 'normal', 'normal' FROM users {user_filter}
            ON CONFLICT(client_id) DO NOTHING""",
        parameters,
    )
    db.execute(
        f"""WITH grades(grade) AS (VALUES ('basic'), ('advanced'), ('premium'))
            INSERT INTO nutrient_inventory (client_id, grade, quantity)
            SELECT client_id, grade, 0 FROM users CROSS JOIN grades {user_filter}
            ON CONFLICT(client_id, grade) DO NOTHING""",
        parameters,
    )


def _get_plant(db, client_id):
    row = db.execute(
        "SELECT growth, stage, last_water_date FROM game_states WHERE client_id = ?",
        (client_id,),
    ).fetchone()
    if row is None:
        raise GameStateError(404, "게임 상태를 찾을 수 없습니다.")
    return row


def water_plant(db, client_id, *, today=None):
    """Apply one daily watering. Call inside a write transaction."""
    today = korean_today() if today is None else today
    growth, stored_stage, last_water_date = _get_plant(db, client_id)
    if last_water_date == today:
        raise GameStateError(409, "오늘은 이미 물을 주었습니다.")

    if type(growth) is not int or not 0 <= growth <= 100:
        raise GameStateError(503, "현재 식물 성장 상태를 확인하지 못했습니다.")
    current_stage = stage_for_growth(growth)
    # The schema does not enforce that stage matches growth, so use the canonical
    # stage derived from growth rather than allowing a stale stage to change limits.
    if stored_stage not in {"sprout", "growing", "flowering"}:
        raise GameStateError(503, "현재 식물 성장 단계를 확인하지 못했습니다.")

    maximum = 79 if growth < 80 else 100
    growth = min(growth + 1, maximum, 100)
    stage = stage_for_growth(growth)
    db.execute(
        "UPDATE game_states SET growth = ?, stage = ?, last_water_date = ? WHERE client_id = ?",
        (growth, stage, today, client_id),
    )
    return {"growth": growth, "stage": stage, "waterAvailable": False}


def use_nutrient(db, client_id, grade):
    """Consume exactly one nutrient and apply its growth, inside a write transaction."""
    if grade not in NUTRIENT_GROWTH:
        raise GameStateError(400, "허용되지 않은 영양제 등급입니다.")

    growth, _, _ = _get_plant(db, client_id)
    consumed = db.execute(
        """UPDATE nutrient_inventory SET quantity = quantity - 1
           WHERE client_id = ? AND grade = ? AND quantity > 0""",
        (client_id, grade),
    ).rowcount
    if not consumed:
        raise GameStateError(409, "선택한 영양제가 부족합니다.")

    growth = min(growth + NUTRIENT_GROWTH[grade], 100)
    stage = stage_for_growth(growth)
    db.execute(
        "UPDATE game_states SET growth = ?, stage = ? WHERE client_id = ?",
        (growth, stage, client_id),
    )
    remaining = db.execute(
        "SELECT quantity FROM nutrient_inventory WHERE client_id = ? AND grade = ?",
        (client_id, grade),
    ).fetchone()[0]
    return {"growth": growth, "stage": stage, "grade": grade, "remaining": remaining}
