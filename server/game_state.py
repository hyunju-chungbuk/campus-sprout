def ensure_game_state(db, client_id=None):
    """Fill missing rows at startup or for the user starting collection."""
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
