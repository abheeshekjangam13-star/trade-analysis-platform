#!/usr/bin/env bash
# Replaces the STAGING database with a copy of PRODUCTION, then switches off everything that must not act on staging.
# Run from a machine with gcloud signed in as a project owner (your Mac or Cloud Shell):
#   bash 05-refresh-staging-from-prod.sh
#
# Production is only read (pg_dump: one connection, no locks; ~10 s for ~500 MB). The dump goes to a private file on
# the production VM, streams through this machine to the staging VM (not saved here) and is deleted from both.
# Staging's database services are stopped from before the restore until the cleanup has committed.
#
# Cleanup on staging (production data that must not act there):
#   - live trading off; LIVE strategies become PAPER; open live positions closed, open orders cancelled
#   - production's Kite / Angel One accounts, sessions and keys deleted
#   - push subscriptions and the VAPID key deleted (staging makes its own), email history deleted
#   - PAN and 2FA secrets deleted (those users sign in to staging without 2FA); access log emptied
# Kept: users and passwords, strategies, portfolios, backtests, candles, trades, payments.
set -euo pipefail

ZONE=asia-south1-a
PROD=trade-app
STAGING=trade-staging
APP=/opt/trade/trade-analysis-platform/deploy/gcp
COMPOSE="docker compose -f docker-compose.prod.yml"

on() { local vm=$1; shift; gcloud compute ssh "$vm" --zone "$ZONE" --tunnel-through-iap --command "$*" 2> >(grep -viE "numpy|tcp_upload|^$" >&2); }
# The database settings from a VM's .env, exported. Only DB_* is read: .env is not shell syntax (values such as
# MAIL_FROM=SysGrow <admin@...> or an app password with spaces break `. .env`).
DB_ENV="eval \"\$(sudo grep -E '^DB_(HOST|USER|NAME|PASSWORD)=' $APP/.env | sed 's/^/export /')\""

# Once users work on staging (STAGING_SERVES_USERS=true in its .env), a refresh would wipe their work: refuse.
if on "$STAGING" "sudo grep -q '^STAGING_SERVES_USERS=true' $APP/.env" </dev/null; then
  echo "Refused: staging serves real users (STAGING_SERVES_USERS=true in $STAGING's .env). A refresh would overwrite"
  echo "their strategies, trades and settings with production's. Remove that line there first only if you mean to."
  exit 1
fi

echo "This REPLACES the staging database ($STAGING) with a copy of production ($PROD)."
read -r -p "Type 'refresh' to continue (or pipe it in: echo refresh | bash $0): " answer
[ "$answer" = "refresh" ] || { echo "Cancelled."; exit 1; }

echo "== Stopping staging's database services"
on "$STAGING" "cd $APP && $COMPOSE stop strategy-service market-data-service api-gateway"

echo "== Dumping production (on $PROD)"
on "$PROD" "set -e; $DB_ENV; sudo rm -rf ~/dbcopy; mkdir -p ~/dbcopy && chmod 700 ~/dbcopy
  docker run --rm --network host -e PGPASSWORD=\"\$DB_PASSWORD\" -v ~/dbcopy:/out postgres:16 \
    pg_dump -h \"\$DB_HOST\" -U \"\$DB_USER\" -d \"\$DB_NAME\" -Fc --no-owner --no-acl -f /out/prod.dump
  sudo chmod 600 ~/dbcopy/prod.dump; sudo ls -la ~/dbcopy/prod.dump"

echo "== Restoring into staging"
on "$PROD" "sudo cat ~/dbcopy/prod.dump" | on "$STAGING" "set -e; $DB_ENV
  umask 077; cat > /tmp/prod.dump; trap 'rm -f /tmp/prod.dump' EXIT
  PG=\"docker run --rm -i --network host -e PGPASSWORD=\$DB_PASSWORD -v /tmp/prod.dump:/in/prod.dump:ro postgres:16\"
  \$PG psql -h \"\$DB_HOST\" -U \"\$DB_USER\" -d \"\$DB_NAME\" -qAt -v ON_ERROR_STOP=1 -c 'DROP SCHEMA public CASCADE' -c 'CREATE SCHEMA public' 2>/dev/null
  \$PG pg_restore -h \"\$DB_HOST\" -U \"\$DB_USER\" -d \"\$DB_NAME\" --no-owner --no-acl --exit-on-error /in/prod.dump
  echo restored"
on "$PROD" "sudo rm -rf ~/dbcopy"

echo "== Cleaning up staging's copy"
on "$STAGING" "$DB_ENV; docker run --rm -i --network host -e PGPASSWORD=\"\$DB_PASSWORD\" postgres:16 \
  psql -h \"\$DB_HOST\" -U \"\$DB_USER\" -d \"\$DB_NAME\" -qAt -F' ' -v ON_ERROR_STOP=1" <<'SQL'
BEGIN;
UPDATE trading_control SET live_enabled = false, updated_at = now();
UPDATE strategy_user_mode SET mode = 'PAPER', updated_at = now() WHERE mode = 'LIVE';
UPDATE live_position SET status = 'CLOSED' WHERE status = 'OPEN';
UPDATE trade_order SET status = 'CANCELLED' WHERE status = 'OPEN';
DELETE FROM kite_session; DELETE FROM kite_account; DELETE FROM kite_account_key;
DELETE FROM angel_account; DELETE FROM auth_key;
DELETE FROM push_subscription; DELETE FROM push_vapid_key; DELETE FROM email_notification;
DELETE FROM user_pan; DELETE FROM user_totp;
TRUNCATE access_log;
COMMIT;
SELECT 'live trading on:', live_enabled FROM trading_control;
SELECT 'LIVE strategies:', count(*) FROM strategy_user_mode WHERE mode = 'LIVE';
SELECT 'broker accounts left:', (SELECT count(*) FROM kite_account) + (SELECT count(*) FROM angel_account) + (SELECT count(*) FROM kite_session);
SELECT 'users / strategies:', (SELECT count(*) FROM app_user), (SELECT count(*) FROM strategy);
SQL

echo "== Starting staging"
on "$STAGING" "cd $APP && $COMPOSE --env-file .env up -d 2>&1 | tail -1"
echo "Done. Staging is back in ~2 minutes: https://staging.sysgrowapp.com"
