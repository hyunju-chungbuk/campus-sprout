from uuid import uuid4


GOAL = 5


def find_current_mission(db, client_id):
    return db.execute(
        """SELECT mission_id, state, average_distance_m, started_at FROM missions WHERE client_id = ?
           ORDER BY (state = 'collecting') DESC, rtrim(started_at, 'Z') DESC, rowid DESC LIMIT 1""",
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


def pin_mission_coordinates(db, mission_id):
    # A sensor with no confirmed coordinates can join the snapshot once coordinates are available.
    db.execute(
        """INSERT INTO mission_sensor_coordinates (mission_id, sensor_id, lat, lon)
           SELECT ?, sensor_id, lat, lon FROM sensors WHERE lat IS NOT NULL AND lon IS NOT NULL
           ON CONFLICT(mission_id, sensor_id) DO NOTHING""",
        (mission_id,),
    )


def read_sensor_catalog(db, mission_id=None):
    return db.execute(
        """SELECT sensors.sensor_id, COALESCE(pinned.lat, sensors.lat),
                  COALESCE(pinned.lon, sensors.lon), sensors.enabled
           FROM sensors
           LEFT JOIN mission_sensor_coordinates AS pinned
             ON pinned.sensor_id = sensors.sensor_id AND pinned.mission_id = ?
           ORDER BY sensors.sensor_id""",
        (mission_id,),
    ).fetchall()
