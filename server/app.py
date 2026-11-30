from contextlib import closing
from pathlib import Path
import sqlite3

from flask import Flask


DATABASE_PATH = Path(__file__).resolve().with_name("game.db")


def init_db() -> None:
    with closing(sqlite3.connect(DATABASE_PATH)) as connection:
        connection.execute("PRAGMA journal_mode = WAL")


app = Flask(__name__)
init_db()


@app.get("/health")
def health():
    try:
        with closing(sqlite3.connect(f"{DATABASE_PATH.as_uri()}?mode=rw", uri=True)) as connection:
            connection.execute("PRAGMA user_version").fetchone()
    except sqlite3.Error:
        app.logger.exception("SQLite health check failed")
        return {"status": "unhealthy"}, 503

    return {"status": "ok"}
