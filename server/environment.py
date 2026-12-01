from datetime import datetime, timedelta


UPDATE_INTERVAL = timedelta(minutes=5)


def _category(value, lower, upper):
    if value is None:
        return None
    if value < lower:
        return "low"
    if value < upper:
        return "normal"
    return "high"


def refresh_environment(db, client_id, session_id, now, latest):
    game_state = db.execute(
        "SELECT environment_updated_at FROM game_states WHERE client_id = ?", (client_id,)
    ).fetchone()
    if game_state is None:
        return

    last_update = game_state[0]
    if last_update is not None:
        try:
            previous = datetime.fromisoformat(last_update)
        except ValueError:
            previous = None
        if previous is not None and previous.tzinfo is not None:
            if datetime.fromisoformat(now) - previous < UPDATE_INTERVAL:
                return

    # API-03 stores canonical UTC text. Removing Z keeps whole seconds before their fractions.
    # Rank temperature independently so the known zero readings cannot hide an older valid one.
    average_temperature, average_co2 = db.execute(
        """WITH session_readings AS (
               SELECT measurement_id, sensor_id, rtrim(measured_at, 'Z') AS reading_time,
                      CASE WHEN sensor_id IN ('sensor 31', 'sensor 32') AND temperature_c = 0
                           THEN NULL ELSE temperature_c END AS temperature,
                      co2_ppm
               FROM measurements
               WHERE session_id = ? AND rtrim(measured_at, 'Z') <= ?
           ), ranked AS (
               SELECT temperature, co2_ppm,
                      ROW_NUMBER() OVER (
                          PARTITION BY sensor_id
                          ORDER BY (temperature IS NULL), reading_time DESC, measurement_id DESC
                      ) AS temperature_rank,
                      ROW_NUMBER() OVER (
                          PARTITION BY sensor_id ORDER BY reading_time DESC, measurement_id DESC
                      ) AS co2_rank
               FROM session_readings
           )
           SELECT AVG(CASE WHEN temperature_rank = 1 THEN temperature END),
                  AVG(CASE WHEN co2_rank = 1 THEN co2_ppm END)
           FROM ranked""",
        (session_id, latest.isoformat().removesuffix("+00:00")),
    ).fetchone()
    if average_temperature is None and average_co2 is None:
        return

    db.execute(
        """UPDATE game_states
           SET temperature_state = COALESCE(?, temperature_state),
               co2_state = COALESCE(?, co2_state),
               environment_updated_at = ?
           WHERE client_id = ?""",
        (_category(average_temperature, 15, 30), _category(average_co2, 1000, 2000), now, client_id),
    )
