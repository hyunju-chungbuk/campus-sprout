GOAL = 5


def find_current_mission(db, client_id):
    return db.execute(
        """SELECT mission_id, state, average_distance_m FROM missions WHERE client_id = ?
           ORDER BY (state = 'collecting') DESC, started_at DESC, rowid DESC LIMIT 1""",
        (client_id,),
    ).fetchone()
