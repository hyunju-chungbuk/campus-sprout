BEGIN IMMEDIATE;

CREATE TABLE IF NOT EXISTS users (
    client_id TEXT PRIMARY KEY
) STRICT;

CREATE TABLE IF NOT EXISTS sensors (
    sensor_id TEXT PRIMARY KEY CHECK (
        sensor_id GLOB 'sensor [0-9][0-9]' AND
        sensor_id BETWEEN 'sensor 01' AND 'sensor 34'
    ),
    mac TEXT,
    lat REAL CHECK (lat BETWEEN -90.0 AND 90.0),
    lon REAL CHECK (lon BETWEEN -180.0 AND 180.0),
    enabled INTEGER NOT NULL CHECK (enabled IN (0, 1)),
    map_observed_at TEXT
) STRICT;

CREATE TABLE IF NOT EXISTS collection_sessions (
    session_id TEXT PRIMARY KEY,
    client_id TEXT NOT NULL REFERENCES users(client_id),
    state TEXT NOT NULL CHECK (state IN ('collecting', 'closed')),
    started_at TEXT NOT NULL,
    closed_at TEXT,
    CHECK ((state = 'closed') = (closed_at IS NOT NULL))
) STRICT;

CREATE UNIQUE INDEX IF NOT EXISTS one_collecting_session_per_user
    ON collection_sessions(client_id) WHERE state = 'collecting';

CREATE TABLE IF NOT EXISTS measurement_batches (
    session_id TEXT NOT NULL REFERENCES collection_sessions(session_id),
    batch_id TEXT NOT NULL,
    accepted INTEGER NOT NULL CHECK (accepted >= 0),
    rejected INTEGER NOT NULL CHECK (rejected >= 0),
    request_hash TEXT NOT NULL,
    response_json TEXT NOT NULL CHECK (json_valid(response_json)),
    PRIMARY KEY (session_id, batch_id)
) STRICT;

CREATE TABLE IF NOT EXISTS measurements (
    measurement_id INTEGER PRIMARY KEY,
    session_id TEXT NOT NULL,
    batch_id TEXT NOT NULL,
    sensor_id TEXT NOT NULL REFERENCES sensors(sensor_id),
    measured_at TEXT NOT NULL,
    temperature_c REAL NOT NULL,
    co2_ppm INTEGER NOT NULL CHECK (co2_ppm >= 0),
    rssi INTEGER,
    FOREIGN KEY (session_id, batch_id) REFERENCES measurement_batches(session_id, batch_id),
    UNIQUE (session_id, batch_id, sensor_id, measured_at)
) STRICT;

CREATE INDEX IF NOT EXISTS measurements_by_sensor_and_time
    ON measurements(sensor_id, measured_at);

CREATE TABLE IF NOT EXISTS missions (
    mission_id TEXT PRIMARY KEY,
    client_id TEXT NOT NULL REFERENCES users(client_id),
    state TEXT NOT NULL CHECK (state IN ('collecting', 'completed')),
    average_distance_m REAL CHECK (average_distance_m >= 0),
    started_at TEXT NOT NULL,
    completed_at TEXT,
    CHECK ((state = 'completed') = (average_distance_m IS NOT NULL)),
    CHECK ((state = 'completed') = (completed_at IS NOT NULL))
) STRICT;

CREATE UNIQUE INDEX IF NOT EXISTS one_collecting_mission_per_user
    ON missions(client_id) WHERE state = 'collecting';

CREATE TABLE IF NOT EXISTS mission_sensor_coordinates (
    mission_id TEXT NOT NULL REFERENCES missions(mission_id),
    sensor_id TEXT NOT NULL REFERENCES sensors(sensor_id),
    lat REAL NOT NULL CHECK (lat BETWEEN -90.0 AND 90.0),
    lon REAL NOT NULL CHECK (lon BETWEEN -180.0 AND 180.0),
    PRIMARY KEY (mission_id, sensor_id)
) STRICT;

-- Keep the registered coordinates for missions that were already running during an upgrade.
INSERT INTO mission_sensor_coordinates (mission_id, sensor_id, lat, lon)
SELECT mission_id, sensor_id, lat, lon
FROM missions CROSS JOIN sensors
WHERE missions.state = 'collecting' AND lat IS NOT NULL AND lon IS NOT NULL
ON CONFLICT(mission_id, sensor_id) DO NOTHING;

CREATE TABLE IF NOT EXISTS mission_sensors (
    mission_id TEXT NOT NULL REFERENCES missions(mission_id),
    sensor_id TEXT NOT NULL REFERENCES sensors(sensor_id),
    accepted_order INTEGER NOT NULL,
    accepted_at TEXT NOT NULL,
    selected INTEGER NOT NULL DEFAULT 0 CHECK (selected IN (0, 1)),
    PRIMARY KEY (mission_id, sensor_id),
    UNIQUE (mission_id, accepted_order)
) STRICT;

CREATE TABLE IF NOT EXISTS rewards (
    mission_id TEXT PRIMARY KEY REFERENCES missions(mission_id),
    grade TEXT NOT NULL CHECK (grade IN ('basic', 'advanced', 'premium')),
    quantity INTEGER NOT NULL CHECK (quantity = 1),
    granted_at TEXT NOT NULL
) STRICT;

CREATE TABLE IF NOT EXISTS game_states (
    client_id TEXT PRIMARY KEY REFERENCES users(client_id),
    growth INTEGER NOT NULL CHECK (growth BETWEEN 0 AND 100),
    stage TEXT NOT NULL,
    temperature_state TEXT NOT NULL CHECK (temperature_state IN ('low', 'normal', 'high')),
    co2_state TEXT NOT NULL CHECK (co2_state IN ('low', 'normal', 'high')),
    environment_updated_at TEXT,
    last_water_date TEXT
) STRICT;

CREATE TABLE IF NOT EXISTS nutrient_inventory (
    client_id TEXT NOT NULL REFERENCES users(client_id),
    grade TEXT NOT NULL CHECK (grade IN ('basic', 'advanced', 'premium')),
    quantity INTEGER NOT NULL CHECK (quantity >= 0),
    PRIMARY KEY (client_id, grade)
) STRICT;

-- Build the selection before completing the mission, then grant its reward in the same transaction.
CREATE TRIGGER IF NOT EXISTS missions_require_selection
BEFORE INSERT ON missions
WHEN NEW.state = 'completed' OR EXISTS (
    SELECT 1 FROM missions WHERE mission_id = NEW.mission_id AND state = 'completed'
)
BEGIN
    SELECT RAISE(ABORT, 'completed missions must preserve their selection');
END;

-- Replace the previous check so a live map refresh cannot invalidate pinned coordinates.
DROP TRIGGER IF EXISTS missions_validate_completion;
CREATE TRIGGER missions_validate_completion
BEFORE UPDATE ON missions
WHEN NEW.state = 'completed' AND OLD.state = 'collecting'
BEGIN
    SELECT RAISE(ABORT, 'a completed mission requires five selected sensors')
    WHERE (SELECT COUNT(*) FROM mission_sensors
           WHERE mission_id = NEW.mission_id AND selected = 1) <> 5;

    SELECT RAISE(ABORT, 'selected sensors require installation coordinates')
    WHERE EXISTS (
        SELECT 1 FROM mission_sensors AS chosen
        JOIN sensors USING (sensor_id)
        LEFT JOIN mission_sensor_coordinates AS pinned
          ON pinned.mission_id = chosen.mission_id AND pinned.sensor_id = chosen.sensor_id
        WHERE chosen.mission_id = NEW.mission_id AND chosen.selected = 1
          AND (COALESCE(pinned.lat, sensors.lat) IS NULL OR COALESCE(pinned.lon, sensors.lon) IS NULL)
    );
END;

CREATE TRIGGER IF NOT EXISTS missions_preserve_completion
BEFORE UPDATE ON missions
WHEN OLD.state = 'completed' OR EXISTS (
    SELECT 1 FROM missions WHERE mission_id = NEW.mission_id AND state = 'completed'
)
BEGIN
    SELECT RAISE(ABORT, 'completed missions are immutable');
END;

CREATE TRIGGER IF NOT EXISTS mission_sensors_preserve_insert
BEFORE INSERT ON mission_sensors
WHEN EXISTS (SELECT 1 FROM missions WHERE mission_id = NEW.mission_id AND state = 'completed')
BEGIN
    SELECT RAISE(ABORT, 'completed mission sensors are immutable');
END;

CREATE TRIGGER IF NOT EXISTS mission_sensors_preserve_update
BEFORE UPDATE ON mission_sensors
WHEN EXISTS (
    SELECT 1 FROM missions
    WHERE mission_id IN (OLD.mission_id, NEW.mission_id) AND state = 'completed'
)
BEGIN
    SELECT RAISE(ABORT, 'completed mission sensors are immutable');
END;

CREATE TRIGGER IF NOT EXISTS mission_sensors_preserve_delete
BEFORE DELETE ON mission_sensors
WHEN EXISTS (SELECT 1 FROM missions WHERE mission_id = OLD.mission_id AND state = 'completed')
BEGIN
    SELECT RAISE(ABORT, 'completed mission sensors are immutable');
END;

CREATE TRIGGER IF NOT EXISTS rewards_validate_grant
BEFORE INSERT ON rewards
BEGIN
    SELECT RAISE(ABORT, 'a mission reward has already been granted')
    WHERE EXISTS (SELECT 1 FROM rewards WHERE mission_id = NEW.mission_id);

    SELECT RAISE(ABORT, 'reward must match a completed mission and its distance grade')
    WHERE NOT EXISTS (
        SELECT 1 FROM missions
        WHERE mission_id = NEW.mission_id AND state = 'completed'
          AND NEW.grade = CASE
              WHEN average_distance_m < 50 THEN 'basic'
              WHEN average_distance_m < 100 THEN 'advanced'
              ELSE 'premium'
          END
    );
END;

CREATE TRIGGER IF NOT EXISTS rewards_preserve_update
BEFORE UPDATE ON rewards
BEGIN
    SELECT RAISE(ABORT, 'granted rewards are immutable');
END;

CREATE TRIGGER IF NOT EXISTS rewards_preserve_delete
BEFORE DELETE ON rewards
BEGIN
    SELECT RAISE(ABORT, 'granted rewards are immutable');
END;

COMMIT;
