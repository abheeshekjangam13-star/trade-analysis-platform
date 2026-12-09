# Deploying on Google Cloud (GCP)

```
            your domain (HTTPS)                      Zerodha sees this static IP
                    │                                            ▲
                    ▼                                            │
 ┌──────────────── VM "trade-app" · e2-standard-2 · asia-south1 (Mumbai) · static IP ───────────────┐
 │  web (Caddy): UI + free HTTPS certificate ── /api/* ──► api-gateway ──► strategy / market-data /  │
 │                                                          (Eureka)      indicator services          │
 └──────────────────────────────────────────────┬───────────────────────────────────────────────────┘
                                                 │ private network (no public IP)
                                   Cloud SQL PostgreSQL 16 "trade-db" (daily backups)
```

- **One VM** runs everything in Docker. Only ports 80/443 are open to the internet; SSH goes through Google's
  IAP tunnel, so port 22 is not open to the world.
- **Cloud SQL** keeps the data, with automatic daily backups (7 kept) and point-in-time recovery.
- The VM's **static IP** is the one address Zerodha sees for API orders (SEBI requires a registered static IP).
- Files here: `01-create-gcp-resources.sh` (GCP resources), `02-setup-vm.sh` (Docker on the VM),
  `03-deploy.sh` (deploy/update), `04-copy-local-data.sh` (optional: copy your local data),
  `docker-compose.prod.yml`, `services.Dockerfile`, `web.Dockerfile`, `Caddyfile`, `.env.example`.

**Cost (approx., Mumbai):** VM ~$59, Cloud SQL db-g1-small ~$30, disk + static IP ~$8 → **about $95–100
(₹8,000–8,500) a month**. The $300 free credit covers roughly the first 3 months. Set a budget alert (step 1).

## 0. Before you start

SysGrow production values used throughout this guide:

| What | Value |
|---|---|
| Google account (GCP owner, certificates, email sender) | `admin@sysgrowapp.com` (Google Workspace) |
| GCP project | `project-757bc2c7-9827-4b72-adb` (moved into the `sysgrowapp.com` organization) |
| App address (`DOMAIN`) | `sysgrowapp.com` |
| Kite redirect URL (production Kite app) | `https://sysgrowapp.com/kite/callback` |
| Razorpay webhook | `https://sysgrowapp.com/api/payments/webhook` |

1. **Commit and push both repositories** – the VM deploys what is on GitHub (`main`).
2. Have the DNS settings for `sysgrowapp.com` at hand (you'll add one `A` record for `app`).

## 1. GCP account and project (in the browser, as admin@sysgrowapp.com)

1. Sign in at console.cloud.google.com as `admin@sysgrowapp.com` and accept the terms. As a Workspace domain,
   `sysgrowapp.com` gets a GCP **organization** automatically; the production project (`project-757bc2c7-9827-4b72-adb`) was moved into it from a personal organization; a new setup would create its project there.
2. Billing: create a **Business** billing account in the name of RA ALLIANCE LLP (with its GSTIN), so invoices are
   in the company's name. A new billing account gets the free-trial credit. Link it to the project.
3. Billing → **Budgets & alerts** → budget ₹10,000/month with alerts at 50 %, 90 %, 100 %.
4. Newer Workspace organizations allow only `@sysgrowapp.com` members in IAM (`iam.allowedPolicyMemberDomains`).
   Use `admin@sysgrowapp.com` for everything, or relax that policy before adding a personal Gmail account.

## 2. Create the resources (Cloud Shell, ~10 minutes)

Open Cloud Shell (the `>_` button in the console), then:

```bash
gcloud config set project project-757bc2c7-9827-4b72-adb
git clone https://github.com/abheeshekjangam13-star/trade-analysis-platform.git
cd trade-analysis-platform/deploy/gcp && bash 01-create-gcp-resources.sh
```

It prints three things — **save them**:
- the **static IP**,
- the **Cloud SQL private IP** (`DB_HOST`),
- the **database password** (shown only once).

Then, wherever `sysgrowapp.com`'s DNS is managed, add a DNS record: **`A`  `app` → the static IP** (TTL 300).
The Workspace MX records and the bare `sysgrowapp.com` are untouched. Check it before the first deploy (Caddy can
only get the HTTPS certificate once it resolves):

```bash
dig +short sysgrowapp.com     # must print the static IP
```

Caddy also tries `www.sysgrowapp.com` (the `www.` redirect in the `Caddyfile`); with no DNS record for it, that
only logs certificate retries and does not affect the site.

## 3. Set up the VM

```bash
gcloud compute ssh trade-app --zone asia-south1-a --tunnel-through-iap
# on the VM:
curl -fsSLO https://raw.githubusercontent.com/abheeshekjangam13-star/trade-analysis-platform/main/deploy/gcp/02-setup-vm.sh
bash 02-setup-vm.sh        # private repos: GitHub username + a read-only personal access token
exit                       # log out and back in so docker works without sudo
```

(If the repository is private, the `curl` line needs a token too; or paste the script's contents into
`nano 02-setup-vm.sh` instead.)

**Private UI repository: let the VM pull it with a read-only deploy key**, so `03-deploy.sh` always gets the
latest UI from GitHub (no tokens on the VM, no copying bundles):

```bash
# on the VM
ssh-keygen -t ed25519 -N "" -C "trade-app VM read-only" -f ~/.ssh/github_ui
ssh-keyscan -t ed25519 github.com >> ~/.ssh/known_hosts   # fingerprint must be SHA256:+DiY3wvvV6TuJJhbpZisF/zLDA0zPMSvHdkr4UvCOqU
cat ~/.ssh/github_ui.pub   # GitHub → trade-analysis-ui → Settings → Deploy keys → Add (leave "Allow write access" off)
cd /opt/trade/trade-analysis-ui
git config core.sshCommand "ssh -i ~/.ssh/github_ui -o IdentitiesOnly=yes"
git remote set-url origin git@github.com:abheeshekjangam13-star/trade-analysis-ui.git
git pull --ff-only
```

## 4. Settings (.env on the VM)

```bash
gcloud compute ssh trade-app --zone asia-south1-a --tunnel-through-iap
cd /opt/trade/trade-analysis-platform/deploy/gcp
cp .env.example .env && chmod 600 .env
openssl rand -base64 48   # → AUTH_JWT_SECRET
openssl rand -base64 32   # → KITE_ENCRYPTION_KEY  (keep it forever: it decrypts users' saved Kite secrets)
nano .env                 # DOMAIN, ACME_EMAIL, DB_HOST, DB_PASSWORD, the two keys above, KITE_API_KEY/SECRET
```

SysGrow values in `.env` (email settings: section 8):

```bash
DOMAIN=sysgrowapp.com
ACME_EMAIL=admin@sysgrowapp.com
KITE_API_KEY=        # the production Kite app's key (section 7), not the one you use locally
KITE_API_SECRET=
```

Keep a copy of `.env` somewhere safe (a password manager). It is the only place these secrets live.

## 5. (Optional) Copy your local data

To keep your users, strategies, backtests and candle history, run `04-copy-local-data.sh` on your Mac **before
the first deploy** and follow what it prints. Skip it to start with an empty database (the first visitor then
creates the admin account on the login page).

## 6. Deploy

```bash
bash /opt/trade/trade-analysis-platform/deploy/gcp/03-deploy.sh
```

The first build takes ~10–15 minutes (Maven + npm). It prints `Up: https://sysgrowapp.com` when ready.
Caddy gets the HTTPS certificate automatically once the DNS record points at the VM.

**Updates later:** push to GitHub, then run the same `03-deploy.sh` again.

## 7. After the first deploy

- **Kite apps (one per environment):** a Kite Connect app has one redirect URL, and Kite sends the login back to
  whatever is saved on the app (the app itself sends no redirect URL; the UI shows `<its own address>/kite/callback`).
  So keep your local app on `http://localhost:5173/kite/callback`, and create a **separate production app** in the
  Kite developer console with the redirect URL **`https://sysgrowapp.com/kite/callback`**; its key and secret
  go in the VM's `.env` (`KITE_API_KEY`, `KITE_API_SECRET`). Users who connect their own Kite app (My Kite account)
  need `https://sysgrowapp.com/kite/callback` on it too (or a separate app for production).
- **Log in to Kite** from Market data (admin) each trading day, as before.
  When market data uses a user's own Kite app (the same app and Kite user, as Usha's), one login serves both: the
  user's login on My account also feeds market data, and an admin's Market Data login is saved to that user's account.
- **Email and Razorpay:** see section 8.
- **Live trading** starts off. To turn it on: register the static IP with Zerodha (Kite developer console → your
  app → IP whitelist), run strategies in PAPER first, then an admin turns it on with the **Live trading** switch on
  the Trading page (no redeploy). Turning it off stops new live orders and entries at once; open live positions are
  still managed and closed.

## 8. Email and payments (Razorpay)

Every message to users goes out by email:
- **Sign-up and account:** sign-up received (plus an alert to admins), approved or rejected (with your remarks),
  account created.
- **Payments:** payment received, payment failed.
- **Plan:** plan changed by an admin, a reminder 3 days before a paid plan ends, and a notice when it has ended.
- **Security:** password changed.

Until email is set up, emails are only written to the log. Check the setup any time under **Users → Email and
payments** (admins only): it shows what is on, what is missing, and has a **Send test email** button. The deploy
script prints the same at the end.

Every change below is made in `/opt/trade/trade-analysis-platform/deploy/gcp/.env` on the VM, followed by
`./03-deploy.sh`.

### Email (SMTP)

GCP blocks outgoing port 25, so use port **587** (STARTTLS), which works. SysGrow uses its Google Workspace
(first row); the others are alternatives:

| Provider | MAIL_HOST | MAIL_USERNAME / MAIL_PASSWORD | Notes |
|---|---|---|---|
| Gmail / Google Workspace | `smtp.gmail.com` | your address / an **app password** (Google Account → Security → 2-Step Verification → App passwords) | ~500 emails/day; fine to start |
| Brevo (Sendinblue) | `smtp-relay.brevo.com` | your Brevo login / the SMTP key (Brevo → SMTP & API) | free 300/day; verify your domain |
| Zoho Mail | `smtp.zoho.in` | your address / an app password | |

```bash
MAIL_HOST=smtp.gmail.com
MAIL_PORT=587
MAIL_USERNAME=alerts@sysgrowapp.com
MAIL_PASSWORD=the-app-password          # not your normal password
MAIL_FROM=SysGrow <alerts@sysgrowapp.com>
MAIL_REPLY_TO=support@sysgrowapp.com   # replies reach support (the default)
```

Every user email goes out from `alerts@sysgrowapp.com` (its own Workspace user); replies go to
`support@sysgrowapp.com`, the address on the Contact page. The app password: sign in as alerts@, turn on 2-Step
Verification, then Google Account → Security → App passwords (if that option is missing, allow it in the Workspace
Admin console).

Then:
1. Run `./03-deploy.sh`.
2. Open **Users → Email and payments → Send test email**. It goes to your admin account's address, so set one
   on your user first.
3. If it fails, the error is shown there, and every email's status is listed below it, with **Retry** for failed
   ones.

For good delivery (not spam), add to `sysgrowapp.com`'s DNS:
- **SPF:** `TXT` `@` → `v=spf1 include:_spf.google.com ~all` (if an SPF record already exists, add the include to
  it rather than creating a second one).
- **DKIM:** Workspace Admin console → Apps → Google Workspace → Gmail → Authenticate email → generate, add the
  `TXT` record it shows, then click *Start authentication*.

### Razorpay

1. Sign up at razorpay.com and finish KYC (needed for live payments; test mode works before that).
2. **Test mode first:** Dashboard → Account & Settings → API Keys → *Generate test key*. Put the key id
   (`rzp_test_…`) and secret in `.env` as `RAZORPAY_KEY_ID` and `RAZORPAY_KEY_SECRET`.
3. **Webhook:** Dashboard → Account & Settings → Webhooks → *Add new webhook*.
   - URL: `https://sysgrowapp.com/api/payments/webhook`
   - Secret: any long random string (`openssl rand -hex 24`); put the same value in `RAZORPAY_WEBHOOK_SECRET`.
   - Active events: `payment.captured`, `payment.failed`, `order.paid`.

   The webhook activates a plan even if the user closes the browser mid-payment, and emails them if a payment fails.
4. Run `./03-deploy.sh`. Then, as a test user, use **My account → Subscription → Pay** with Razorpay's test card
   `4111 1111 1111 1111` (any future expiry, any CVV) and check that the plan activates and the "Payment received"
   email arrives.
5. **Go live:** switch the Dashboard to Live mode, generate live keys (`rzp_live_…`), add the same webhook again in
   Live mode (it has its own secret), update the three `RAZORPAY_*` values, and redeploy. The admin panel then shows
   *Razorpay live*.

Prices come from the app (`Plan.java`: Gold ₹1,499, Premium ₹2,499 for 30 days); the server sets the amount, so
nothing to configure in Razorpay for plans.

## Everyday commands (on the VM, in `deploy/gcp`)

```bash
docker compose -f docker-compose.prod.yml ps                       # what is running
docker compose -f docker-compose.prod.yml logs -f strategy-service # follow one service's log
docker compose -f docker-compose.prod.yml restart strategy-service # restart one service
```

Backups: Cloud SQL → `trade-db` → Backups (daily, 7 kept; restore from there or to a point in time).

## Staging (paper trading only)

A second VM for testing changes before they reach production. It has **its own static IP that is never registered
with Zerodha**, so Kite refuses any live order from it, whatever the app's switches say.

| | Staging | Production |
|---|---|---|
| VM | `trade-staging` (e2-medium) | `trade-app` (e2-standard-2) |
| Static IP | `34.93.182.13` (never whitelisted) | `34.14.193.35` (whitelisted with Zerodha) |
| Address | `https://sysgrowapp.com` (was `staging.sysgrowapp.com`, still redirected: `OLD_DOMAINS`) | the production domain |
| Database | `trade_analysis_staging`, user `trade_staging` (same Cloud SQL instance) | `trade_analysis`, user `trade` |
| Branch (both repos) | `staging` | `main` |
| Kite app | a separate one, redirect `https://sysgrowapp.com/kite/callback` | the production app |
| Email / Razorpay | email off (only logged); Razorpay test keys only | live |

The staging database user owns only its own database and is not in `cloudsqlsuperuser`; the production database
accepts connections from `trade` only (`REVOKE CONNECT ON DATABASE trade_analysis FROM PUBLIC`), so staging can't
read production data.

**Created with** (from this folder, in Cloud Shell or with `gcloud` signed in as admin@sysgrowapp.com):

```bash
VM=trade-staging IP_NAME=trade-staging-ip DB_NAME=trade_analysis_staging DB_USER=trade_staging \
MACHINE_TYPE=e2-medium bash 01-create-gcp-resources.sh
```

then `02-setup-vm.sh` on the VM, its own read-only deploy key for `trade-analysis-ui` (as in section 3), both repos
checked out on `staging` (`git checkout -B staging origin/staging`), and a `.env` like production's but with the
values in the table above. DNS: **`A` `@` and `A` `www` → `34.93.182.13`** and **`A` `staging` → `34.93.182.13`** (kept, so old links redirect) at
`sysgrowapp.com`'s DNS provider.

**Workflow:** push to `staging` in either repo, deploy staging, test (paper trades), then merge `staging` into
`main` and deploy production:

```bash
gcloud compute ssh trade-staging --zone asia-south1-a --tunnel-through-iap \
  --command 'bash /opt/trade/trade-analysis-platform/deploy/gcp/03-deploy.sh'
```

Never put production's `KITE_API_KEY`, `KITE_ENCRYPTION_KEY`, Razorpay live keys or mail settings on staging, and
never add `34.93.182.13` to any Kite app's IP whitelist.

**Connections:** production and staging share one Cloud SQL instance (db-g1-small: 50 connections). `DB_POOL_SIZE`
in `.env` sets each service's pool (JDBC and the gateway's R2DBC): production leaves it at the default 10 (30 in
all), staging sets `DB_POOL_SIZE=3` (9). Without it, starting staging uses up the instance and production can't
reconnect after a restart.

**Copying production data to staging:** `bash 05-refresh-staging-from-prod.sh` (from a machine with `gcloud`). It
replaces the staging database with a copy of production, then switches off what must not act on staging: live trading
off and LIVE strategies set to PAPER, production's broker accounts and sessions, the push key and subscriptions, email
history, PAN and 2FA secrets. Users and passwords, strategies, portfolios, backtests, candles and trades are kept.
Staging's market data needs its own Kite app and a daily Kite login on staging, like production.
Once users work on staging, `STAGING_SERVES_USERS=true` in staging's `.env` makes the script refuse, so their work is
never overwritten.

## Trading IP groups (more families trading live)

Zerodha (and Angel One) accept API orders only from the static IP registered on the user's app, and one static IP may
be shared only within a family. Each family trading live is a **trading IP group**:

- `default` is the trading VM's own static IP (production: `34.14.193.35`, Usha's family). Users see it as their trading IP only when they are on the live-access allowlist; everyone else in `default` (every new user) is told their IP is being set up until the admin moves them to their own group.
- Every other group has its own small proxy VM with its own static IP. The app sends that group's users' broker calls
  through it (HTTPS CONNECT: the proxy never sees keys or tokens). There is **never a fallback** to another group's IP.

**Add a group** (staging first: `FOR_VM=trade-staging`):

```bash
bash 06-create-egress-proxy.sh B
```

It prints the public IP and an `EGRESS_GROUPS` entry. Put it in the trading VM's `.env` (comma-separated with any
others) together with that VM's own IP, then run `03-deploy.sh` there:

```bash
EGRESS_GROUPS=B=10.160.0.10:8888@34.x.x.x
EGRESS_DEFAULT_PUBLIC_IP=34.14.193.35
```

Then, on the Trading page (**Trading IPs**), move the family's users into group `B` (only while they have no LIVE
strategies or open live positions), and have each of them register the group's IP on their Kite / Angel One app. Their
Account page shows them which IP to register.

**When a proxy is down** (checked every minute in market hours): its users get no new live entries, and admins get a
phone alert and an email naming them. Exits keep retrying through the same proxy; if it stays down, close those
positions in Kite and check the proxy VM (`gcloud compute ssh egress-b --zone asia-south1-a --tunnel-through-iap`,
`sudo systemctl status tinyproxy`, `sudo journalctl -u tinyproxy`).

## Moving a server to a new address

The address is the `DOMAIN` line of the VM's `.env`; the app takes every link it builds from it. To move (done for
`staging.sysgrowapp.com` → `sysgrowapp.com`, after deleting Squarespace's default records for `@` and `www`), with the market closed:

1. DNS: an `A` record for the new name → the VM's static IP (the IP, and so the Zerodha whitelist, does not change).
   Wait until `dig +short <new name>` prints it. Keep the old name's record.
2. `.env`: `DOMAIN=<new name>` and `OLD_DOMAINS=<old name>`; deploy. Caddy gets a certificate for the new name and sends
   every old link, path and query included, to it (broker login callbacks too).
3. Razorpay → Webhooks: the URL becomes `https://<new name>/api/payments/webhook` (same secret); update the website in
   the business settings. Kite developer console: add `https://<new name>/kite/callback` to the platform Kite app.
4. Check: `/api/auth/status` on the new name, a login, a Kite connection, a test payment page.

Users log in once more on the new address (logins are kept per address) and reinstall the Android app from it. Users'
own Kite / Angel One apps keep working through the redirect; ask them to change the Redirect URL to the new address
(their account page shows it).
