from contextlib import closing
from pathlib import Path
import sqlite3

from flask import Flask

from dashboard import dashboard
from game_state import ensure_game_state
from routes_collection import create_collection_blueprint
from routes_game import create_game_blueprint
from routes_mission import create_mission_blueprint
from webview_cors import allow_webview_cors


SERVER_DIR = Path(__file__).resolve().parent
DATABASE_PATH = SERVER_DIR / "game.db"
SCHEMA_PATH = SERVER_DIR / "schema.sql"


def connect_db(database_path: Path, *, existing_only: bool = False) -> sqlite3.Connection:
    if existing_only:
        connection = sqlite3.connect(f"{database_path.resolve().as_uri()}?mode=rw", uri=True)
    else:
        connection = sqlite3.connect(database_path)
    connection.execute("PRAGMA foreign_keys = ON")
    return connection


def init_db(database_path: Path = DATABASE_PATH) -> None:
    with closing(connect_db(database_path)) as connection, connection:
        connection.execute("PRAGMA journal_mode = WAL")
        connection.executescript(SCHEMA_PATH.read_text(encoding="utf-8"))
        connection.execute("BEGIN IMMEDIATE")
        columns = {column[1] for column in connection.execute("PRAGMA table_info(sensors)")}
        if "map_observed_at" not in columns:
            connection.execute("ALTER TABLE sensors ADD COLUMN map_observed_at TEXT")
        ensure_game_state(connection)


app = Flask(__name__)
app.config["DATABASE_PATH"] = DATABASE_PATH
init_db(app.config["DATABASE_PATH"])
app.register_blueprint(create_collection_blueprint(connect_db))
app.register_blueprint(create_mission_blueprint(connect_db))
app.register_blueprint(create_game_blueprint(connect_db))
app.register_blueprint(dashboard)
app.after_request(allow_webview_cors)


@app.get("/health")
def health():
    try:
        with closing(connect_db(app.config["DATABASE_PATH"], existing_only=True)) as connection:
            connection.execute("PRAGMA user_version").fetchone()
    except sqlite3.Error:
        app.logger.exception("SQLite health check failed")
        return {"status": "unhealthy"}, 503

    return {"status": "ok"}
