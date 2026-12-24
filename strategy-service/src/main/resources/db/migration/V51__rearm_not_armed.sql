-- The "not armed today" memory of the armed-again alert, kept across restarts: a level seen NOT ARMED is recorded here,
-- and a restart reloads today's rows instead of forgetting them (so a re-arm after a restart is still announced).
CREATE TABLE IF NOT EXISTS rearm_not_armed (
    not_armed_key VARCHAR(200) NOT NULL,
    not_armed_day DATE NOT NULL,
    PRIMARY KEY (not_armed_key, not_armed_day)
);
