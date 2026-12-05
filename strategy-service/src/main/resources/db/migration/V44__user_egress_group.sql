-- Outbound IP group for a user's own broker calls (Zerodha: one static IP per family). NULL = this server's own IP
-- (the default group); other groups go through their own proxy VM (EGRESS_GROUPS). Set by an admin on the Trading page.
-- IF NOT EXISTS: staging already has the column (its V42); main skips V42, so here it is V44.
ALTER TABLE app_user ADD COLUMN IF NOT EXISTS egress_group VARCHAR(32);
