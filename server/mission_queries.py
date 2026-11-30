from uuid import uuid4


GOAL = 5


def find_current_mission(db, client_id):
    return db.execute(
        """SELECT mission_id, state, average_distance_m FROM missions WHERE client_id = ?
           ORDER BY (state = 'collecting') DESC, started_at DESC, rowid DESC LIMIT 1""",
        (client_id,),
    ).fetchone()


def insert_collecting_mission(db, client_id, started_at):
    mission_id = str(uuid4())
    db.execute(
        """INSERT INTO missions (mission_id, client_id, state, started_at)
           VALUES (?, ?, 'collecting', ?)""",
        (mission_id, client_id, started_at),
    )
    return mission_id
