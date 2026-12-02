-- Outbound IP group for a user's own broker calls (Zerodha: one static IP per family). NULL = this server's own IP
-- (the default group); other groups go through their own proxy VM (EGRESS_GROUPS). Set by an admin on the Trading page.
ALTER TABLE app_user ADD COLUMN egress_group VARCHAR(32);
