from contextlib import closing
import hmac
import json
import os
from pathlib import Path
import sqlite3

from flask import Blueprint, current_app, g, render_template, request


dashboard = Blueprint("dashboard", __name__)
PAGE_SIZE = 30

COUNTS_SQL = """
    SELECT (SELECT COUNT(*) FROM sensors) AS sensors,
           (SELECT COUNT(*) FROM sensors WHERE enabled = 1) AS active_sensors,
           (SELECT COUNT(*) FROM users) AS users,
           (SELECT COUNT(*) FROM collection_sessions) AS sessions,
           (SELECT COUNT(*) FROM measurements) AS measurements,
           (SELECT COUNT(*) FROM missions WHERE state = 'completed') AS completed_missions
"""

MISSIONS_SQL = """
    SELECT m.mission_id, m.client_id, m.state, m.average_distance_m, r.grade AS reward_grade,
           (SELECT COUNT(*) FROM mission_sensors s WHERE s.mission_id = m.mission_id) AS sensor_count,
           (SELECT json_group_array(sensor_id) FROM (
                SELECT sensor_id FROM mission_sensors
                WHERE mission_id = m.mission_id AND selected = 1 ORDER BY accepted_order
           )) AS selected_sensors
    FROM missions m LEFT JOIN rewards r USING (mission_id)
    ORDER BY rtrim(m.started_at, 'Z') DESC, m.rowid DESC
    LIMIT ? OFFSET ?
"""

USERS_SQL = """
    SELECT u.client_id, g.growth, g.stage, g.temperature_state, g.co2_state,
           b.quantity AS basic, a.quantity AS advanced, p.quantity AS premium
    FROM users u LEFT JOIN game_states g USING (client_id)
    LEFT JOIN nutrient_inventory b ON b.client_id = u.client_id AND b.grade = 'basic'
    LEFT JOIN nutrient_inventory a ON a.client_id = u.client_id AND a.grade = 'advanced'
    LEFT JOIN nutrient_inventory p ON p.client_id = u.client_id AND p.grade = 'premium'
    ORDER BY u.client_id
    LIMIT ? OFFSET ?
"""

BATCHES_SQL = """
    SELECT b.session_id, b.batch_id, s.client_id, b.accepted, b.rejected
    FROM measurement_batches b JOIN collection_sessions s USING (session_id)
    ORDER BY b.rowid DESC
    LIMIT ? OFFSET ?
"""


@dashboard.before_request
def authenticate():
    username = os.environ.get("DASHBOARD_USERNAME")
    password = os.environ.get("DASHBOARD_PASSWORD")
    if not username or not password:
        return {"error": "서버에 대시보드 관리 계정을 설정하세요."}, 503

    auth = request.authorization
    if auth is not None and auth.type == "basic":
        password_bytes = password.encode("utf-8")
        user_matches = hmac.compare_digest((auth.username or "").encode("utf-8"), username.encode("utf-8"))
        password_matches = hmac.compare_digest((auth.password or "").encode("utf-8"), password_bytes)
        if user_matches and password_matches:
            g.dashboard_mask_key = password_bytes
            return None

    return {"error": "관리자 인증이 필요합니다."}, 401, {
        "WWW-Authenticate": 'Basic realm="Campus Sprout Dashboard", charset="UTF-8"',
    }


@dashboard.after_request
def protect_response(response):
    response.headers["Cache-Control"] = "no-store"
    response.headers["X-Content-Type-Options"] = "nosniff"
    response.headers["Content-Security-Policy"] = "default-src 'self'; frame-ancestors 'none'; base-uri 'none'"
    return response


def _masked_id(prefix, *parts):
    value = json.dumps([prefix, *parts], ensure_ascii=False).encode("utf-8")
    digest = hmac.digest(g.dashboard_mask_key, value, "sha256").hex()[:12]
    return f"{prefix}-{digest}"


def _page(db, section, query, total):
    pages = max(1, (total + PAGE_SIZE - 1) // PAGE_SIZE)
    requested = request.args.get(section, default=1, type=int)
    page = max(1, min(requested, pages))
    items = [
        dict(row) for row in db.execute(query, (PAGE_SIZE, (page - 1) * PAGE_SIZE))
    ]
    for item in items:
        item["user"] = _masked_id("U", item.pop("client_id"))
    return {"items": items, "page": page, "pages": pages, "total": total}


def _read_snapshot(db):
    db.row_factory = sqlite3.Row
    db.execute("BEGIN")
    counts = dict(db.execute(COUNTS_SQL).fetchone())
    measurements = [
        dict(row) for row in db.execute(
            """SELECT sensor_id, temperature_c, co2_ppm, measured_at, rssi FROM measurements
               ORDER BY rtrim(measured_at, 'Z') DESC, measurement_id DESC LIMIT 30"""
        )
    ]
    missions = _page(db, "missions", MISSIONS_SQL, db.execute("SELECT COUNT(*) FROM missions").fetchone()[0])
    for mission in missions["items"]:
        mission["selected_sensors"] = json.loads(mission["selected_sensors"])

    users = _page(db, "users", USERS_SQL, counts["users"])
    batches = _page(db, "batches", BATCHES_SQL, db.execute("SELECT COUNT(*) FROM measurement_batches").fetchone()[0])
    for batch in batches["items"]:
        batch["batch"] = _masked_id("B", batch.pop("session_id"), batch.pop("batch_id"))

    return {
        "server": "ok", "database": "ok", "counts": counts,
        "measurements": measurements, "missions": missions, "users": users, "batches": batches,
    }


@dashboard.get("/")
def index():
    return render_template("server_dashboard.html")


@dashboard.get("/api/dashboard")
def data():
    uri = f'{Path(current_app.config["DATABASE_PATH"]).resolve().as_uri()}?mode=ro'
    try:
        with closing(sqlite3.connect(uri, uri=True, timeout=2)) as db:
            return _read_snapshot(db)
    except sqlite3.Error:
        current_app.logger.exception("Dashboard database read failed")
        return {"server": "ok", "database": "error", "error": "데이터베이스를 조회할 수 없습니다."}, 503
