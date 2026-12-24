-- Once-a-day guard for the "armed again" push alert, kept across restarts so a restart cannot repeat a day's alert.
CREATE TABLE IF NOT EXISTS rearm_alert_sent (
    alert_key VARCHAR(200) PRIMARY KEY,
    sent_day  DATE NOT NULL
);
