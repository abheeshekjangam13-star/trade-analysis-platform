#!/usr/bin/env bash
# Creates the proxy VM for one trading IP group (a family trading live from its own static IP):
#   bash 06-create-egress-proxy.sh B                         # for production (only trade-app may use it)
#   FOR_VM=trade-staging bash 06-create-egress-proxy.sh test # a test group only staging may use
# Run from this folder with gcloud signed in as a project owner (Cloud Shell or your Mac). Re-running is safe.
#
# The VM (e2-micro, ~₹850/month with its static IP) runs tinyproxy:
#   - only FOR_VM's internal IP may connect (firewall + tinyproxy Allow); nothing is open to the internet
#   - only HTTPS CONNECT tunnels to api.kite.trade and apiconnect.angelone.in (port 443) are allowed; the proxy never
#     sees keys or tokens (TLS goes end to end)
# It prints the EGRESS_GROUPS entry for the app's .env. Then register the printed static IP on the group's users'
# Kite / Angel One apps, and put the users in the group on the Trading page.
set -euo pipefail

GROUP="${1:?usage: bash 06-create-egress-proxy.sh <group name, e.g. B>}"
[[ "$GROUP" =~ ^[A-Za-z0-9_-]{1,32}$ ]] || { echo "Group names are letters, digits, - and _"; exit 1; }
[ "$(echo "$GROUP" | tr A-Z a-z)" != "default" ] || { echo "'default' is this server's own IP"; exit 1; }
FOR_VM="${FOR_VM:-trade-app}"
PROJECT_ID="${PROJECT_ID:-$(gcloud config get-value project 2>/dev/null)}"
REGION=asia-south1
ZONE=asia-south1-a
LOWER=$(echo "$GROUP" | tr 'A-Z_' 'a-z-')
VM="egress-$LOWER"
IP_NAME="egress-$LOWER-ip"
PORT=8888

[ -n "$PROJECT_ID" ] || { echo "Set a project first: gcloud config set project <PROJECT_ID>"; exit 1; }
gcloud config set project "$PROJECT_ID" >/dev/null
exists() { "$@" >/dev/null 2>&1; }

FOR_IP=$(gcloud compute instances describe "$FOR_VM" --zone "$ZONE" --format='value(networkInterfaces[0].networkIP)')
[ -n "$FOR_IP" ] || { echo "No VM $FOR_VM in $ZONE"; exit 1; }
echo "Group $GROUP: proxy VM $VM, only $FOR_VM ($FOR_IP) may use it"

echo "== Static IP (register this on the group's Kite / Angel One apps)"
exists gcloud compute addresses describe "$IP_NAME" --region "$REGION" \
  || gcloud compute addresses create "$IP_NAME" --region "$REGION" --network-tier PREMIUM
STATIC_IP=$(gcloud compute addresses describe "$IP_NAME" --region "$REGION" --format='value(address)')

echo "== Firewall: proxy port from $FOR_VM only; SSH only through Google's IAP"
exists gcloud compute firewall-rules describe "$VM-from-$FOR_VM" \
  || gcloud compute firewall-rules create "$VM-from-$FOR_VM" --network default --allow "tcp:$PORT" \
       --source-ranges "$FOR_IP/32" --target-tags "$VM"
exists gcloud compute firewall-rules describe egress-proxy-iap-ssh \
  || gcloud compute firewall-rules create egress-proxy-iap-ssh --network default --allow tcp:22 \
       --source-ranges 35.235.240.0/20 --target-tags egress-proxy

STARTUP=$(mktemp)
trap 'rm -f "$STARTUP"' EXIT
cat > "$STARTUP" <<EOF
#!/bin/bash
set -e
if ! command -v tinyproxy >/dev/null; then apt-get update -qq && apt-get install -y -qq tinyproxy unattended-upgrades; fi
cat > /etc/tinyproxy/filter <<'FILTER'
^api\.kite\.trade$
^apiconnect\.angelone\.in$
FILTER
cat > /etc/tinyproxy/tinyproxy.conf <<'CONF'
User tinyproxy
Group tinyproxy
Port $PORT
Listen 0.0.0.0
Timeout 60
MaxClients 50
Allow $FOR_IP
ConnectPort 443
Filter "/etc/tinyproxy/filter"
FilterType ere
FilterDefaultDeny Yes
FilterURLs Off
DisableViaHeader Yes
LogFile "/var/log/tinyproxy/tinyproxy.log"
LogLevel Info
CONF
systemctl enable tinyproxy
systemctl restart tinyproxy
EOF

echo "== VM $VM: e2-micro, Debian 12, tinyproxy, with the static IP"
if exists gcloud compute instances describe "$VM" --zone "$ZONE"; then
  gcloud compute instances add-metadata "$VM" --zone "$ZONE" --metadata-from-file startup-script="$STARTUP" >/dev/null
  echo "   exists: startup script updated (applies on next boot, or run: sudo google_metadata_script_runner startup)"
else
  gcloud compute instances create "$VM" --zone "$ZONE" --machine-type e2-micro \
    --image-family debian-12 --image-project debian-cloud --boot-disk-size 10GB --boot-disk-type pd-balanced \
    --address "$STATIC_IP" --tags "egress-proxy,$VM" --shielded-secure-boot --deletion-protection \
    --metadata-from-file startup-script="$STARTUP"
fi
PROXY_IP=$(gcloud compute instances describe "$VM" --zone "$ZONE" --format='value(networkInterfaces[0].networkIP)')

cat <<EOF

Done (tinyproxy installs itself within ~2 minutes of the first boot).
  Public IP to register on the group's Kite / Angel One apps: $STATIC_IP
  Add to EGRESS_GROUPS in $FOR_VM's .env (comma-separated with any others), then run 03-deploy.sh there:
    $GROUP=$PROXY_IP:$PORT@$STATIC_IP
EOF
