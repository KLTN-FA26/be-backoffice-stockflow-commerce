# Dev server on a single VPS

The shared backend the frontend team builds against. `develop` is deployed automatically: every
push that passes the `build` job is built into an image, pushed to GHCR, and rolled out to the VPS
by the `deploy` job in `.github/workflows/build.yml`. Before a new image goes live, `deploy.sh`
dumps the database to `backups/pre-deploy-*.dump`.

Changes to the deployment itself (this directory, the workflow) go through a pull request into
`develop` like any other change; the pull request runs the build but never deploys.

For an emergency the owner has ordered, `.github/workflows/hotfix-deploy.yml` (started by hand) deploys develop's
head with the same image build, secrets and `deploy.sh`, without waiting for the test shards. It refuses unless the
commit is develop's head, every commit since the last successful deployment came through a merged pull request whose
own `build` check passed, and a reason is given. The workflow's header says when and how to use it.

```
browser ─┬─ api ────────────── DNS-only, straight to the VPS ───────────┐
         └─ jaeger, logs ───── Cloudflare Free ("Full (strict)") ──────┤ 443, Let's Encrypt wildcard;
                                                                       │ these two: Cloudflare ranges only
           VPS ── nginx ─┬─ api.<domain>     → app:8080        (Swagger UI for the frontend)
                         ├─ jaeger.<domain>  → jaeger:16686    (basic auth)
                         └─ logs.<domain>    → dozzle:8080     (basic auth)
                  internal network, no public ports:
                  app · postgres · redis · jaeger · dozzle
                  (postgres also on 127.0.0.1:5432 of the VPS, for SSH tunnels)

         ├─ files ─────────── AWS S3 bucket (presigned links, browser uploads), section 4a
         ├─ product images ── CloudFront → the bucket's product-images/ only
app ─────┴─ e-mail ────────── Resend (api.resend.com); delivery reports back to api.<domain>
```

MinIO and Mailpit were removed on 2026-11-18: files are on AWS S3 and e-mail goes out through Resend. The
compose file at the repository root keeps both for local development.

| URL | For |
|---|---|
| `https://api.<domain>/swagger-ui.html` | the frontend team: every endpoint, try-it-out |
| `https://api.<domain>/api/v1/...` | the API |
| `https://jaeger.<domain>` | traces of every request (team password) |
| `https://logs.<domain>` | live logs of every container in this stack, the application's first (team password) |

| File | Purpose |
|---|---|
| `docker-compose.yml` | the whole stack; only nginx publishes public ports (Postgres: loopback only); a memory limit on everything |
| `.env.example` | every variable; copied to `.env` on the server, never committed |
| `nginx/nginx.conf` | real client IP from Cloudflare, origin lock, flood limits for the DNS-only hosts, per-request DNS |
| `nginx/templates/stockflow.conf.template` | the three sites |
| `nginx/snippets/` | TLS, proxy headers, Cloudflare ranges (generated) |
| `scripts/deploy.sh` | pull, replace, wait for health, roll back on failure |
| `scripts/refresh-cloudflare-ips.sh` | regenerates the Cloudflare range lists |
| `scripts/check-env.sh` | compares the server's `.env` with `.env.example` by name (never prints a value) |

## Memory budget (2 vCPU / 4 GB)

| Service | Limit | Note |
|---|---|---|
| app | 1792 MB | heap 50% (~896 MB); metaspace up to 512 MB (~240 MB used at start), code cache, stacks |
| postgres | 768 MB | shared_buffers 256 MB |
| jaeger | 384 MB | in memory, at most 5,000 traces |
| redis | 192 MB | 128 MB of cache, LRU |
| nginx | 64 MB | |
| dozzle | 64 MB | stores nothing; reads the rotated json-file logs through the Docker socket |
| **total** | **~3.2 GB** | leaves ~0.7 GB for the OS - **add the 2 GB swap below** anyway |

Not here, on purpose: **ClamAV** by default (~1.2 GB; upload scanning is off and the application
logs a warning saying so) and **Elasticsearch** (unused by the code).

**Upload scanning.** On a machine with the memory for it (8 GB), set `COMPOSE_PROFILES=scan` and
`UPLOAD_INSPECTION_ENABLED=true` in `.env`: the first starts the `clamav` service, the second
points the application at it. One without the other fails: scanning on with no scanner refuses
every upload. The first start downloads the signatures (a few minutes) before ClamAV is healthy.

Requests run on **platform threads** (Tomcat's pool of 200), not virtual threads:
`spring.threads.virtual.enabled` is `false` in `application.yml` since 2026-11-28, when virtual threads pinned
inside Jackson's synchronized serializer cache deadlocked the application on this 2-core machine (the comment there
has the details). The database pool (`DB_POOL_MAX`) is still what bounds concurrent database work. To see where a
hung application is stuck: `docker run --rm --pid=container:stockflow-app-1 --user 10001:10001
eclipse-temurin:21-jdk jcmd 1 Thread.dump_to_file -format=text /tmp/threads.txt`, then `docker cp` the file out (the
runtime image has no `jcmd`; this dump also lists virtual threads, which `kill -3` does not).

E-mail (SCRUM-352): every e-mail - production order messages to producers, staff notices, the portal invitation, the
customer order mail (placed, handed to the carrier, delivered, delivery failed, cancelled, part closed, returns) and
the e-invoice - goes out through Resend; there is no SMTP server on this machine any more, so the compose file fixes
`EMAIL_PROVIDER=resend` and switches the SMTP health check off. Set in `/opt/stockflow/.env` `RESEND_API_KEY`
(Resend dashboard, API Keys; "Sending access" is enough) and `RESEND_FROM` (e.g. `"StockFlow <no-reply@your-domain>"`,
on a domain verified in Resend: its SPF and DKIM records in DNS). With either missing the application refuses to
start and deploy.sh rolls back. Optional: `RESEND_REPLY_TO` (Sales' mailbox), `RESEND_WEBHOOK_SECRET` with a webhook
in Resend pointing at `https://api.<domain>/api/v1/notifications/webhooks/resend` for delivery reports (events
`email.delivered`, `email.bounced`, `email.complained`, `email.delivery_delayed`, `email.failed`; any other event is
acknowledged and ignored, so "all events" is fine). Every message reaches a real inbox: customer order mail is off by
default (`CUSTOMER_EMAIL_ENABLED=false`, the business documents leave it to a later phase), and on a server holding
made-up customer addresses keep it off - every bounce counts against the domain at Resend. E-invoice mail to the buyer
is not order mail and is on by default (`EINVOICE_EMAIL_ENABLED=true`): an issued invoice must reach the buyer.
Check with the portal invitation: invite a customer contact whose e-mail you own; the mail arrives and
`notification.delivery_log` has a `SENT` row with a `provider_message_id` (`DELIVERED` once the webhook reports).

Purchasing is gone (4A-8): the six `PO_BUYER_*` / `PO_RECEIVING_ADDRESS` values and
`SUPPLIER_API_ALLOWED_HOSTS` are no longer read and may be removed from `/opt/stockflow/.env`; so may
`MINIO_ROOT_USER`, `MINIO_ROOT_PASSWORD`, `EMAIL_PROVIDER` and `MAIL_HEALTH_ENABLED` since 2026-11-18. Validate with
`docker compose config --quiet` before deploying.

Back-office login rate limit: the Next.js back-office calls the API from its own server, so without
help every admin shares one login rate-limit bucket. Set `BFF_ORIGIN_SECRET` (`openssl rand -hex 32`,
hex only) in `/opt/stockflow/.env` and the SAME value as a server-only env var of the back-office
deployment (never `NEXT_PUBLIC_*`). nginx then accepts the back-office's `X-Stockflow-Client-IP` only
when `X-Stockflow-Bff-Secret` matches, and strips both before Spring; any other caller keeps the
Cloudflare-restored address. Compose refuses an unset or empty value. Rotate both sides together.
B2B onboarding (SCRUM-429) needs `PORTAL_ACTIVATION_URL` in `/opt/stockflow/.env`: the customer portal's
activation page, e.g. `https://portal.<domain>/portal/activate` - the invitation e-mail links to it with the token
appended. Compose refuses a missing or empty value. Without it the application would answer 503
`PORTAL_INVITATION_UNAVAILABLE` to every customer creation, and since self-registration is closed no customer could
be created at all. Check after the deploy: Sales creates a test customer with an address you own and gets 201, and the
invitation that arrives carries the portal link.
Contract e-signing needs `CONTRACT_SIGNING_SECRET` in `/opt/stockflow/.env`: at least 32 characters, generated once with
`openssl rand -base64 48` (64 characters). It seals the company's generated signing key in the database and hashes the
customers' one-time signing codes. Compose refuses a missing or empty value, and the application itself refuses to start
without it (or with a shorter one) in every profile but `local` and `test`: the server runs `dev`, and a default from the
source code would let anyone who read the code unseal the key and check codes offline. Keep it with the database
backups - changing it makes the stored key unreadable (the signer then fails rather than make a new key silently) and ends
the codes in flight. `CONTRACT_SIGNING_KEYSTORE`, `CONTRACT_SIGNING_KEYSTORE_PASSWORD` and
`CONTRACT_VERIFICATION_BASE_URL` stay optional.
Bank transfer instructions (SCRUM-193): set `COMPANY_BANK_NAME`, `COMPANY_BANK_ACCOUNT_NUMBER` and
`COMPANY_BANK_ACCOUNT_NAME` in `/opt/stockflow/.env` - the company account `GET /api/v1/orders/me/{orderId}/transfer-instructions`
tells a customer to transfer to (the transfer content is the order number). They are not required by Compose: while any
is blank that one endpoint answers 503 `TRANSFER_INSTRUCTIONS_UNAVAILABLE` and nothing else is affected, because a
customer must never be shown a made-up account. Check after the deploy: a customer with an unpaid order calls the
endpoint and gets the real account.

Address suggestions (kltn-docs 18 BR-13): set `GOONG_API_KEY` in `/opt/stockflow/.env` - the key of Goong's REST API
(rsapi.goong.io; no map-tiles key is needed). The server calls Goong itself; the key never reaches a browser and is
never logged. Optional: while it is blank the suggestion endpoints answer an empty list, every address input stays a
plain text field, and addresses are saved without coordinates, as before. Check after the deploy: type
"KCN Quang Minh, Mê Linh" in an address form, pick a suggestion, save - the address shows "Đã xác định vị trí trên
bản đồ".

---

## 1. One-time: the VPS

Ubuntu 22.04/24.04.

```bash
# as root
apt update && apt install -y ca-certificates curl rsync apache2-utils
curl -fsSL https://get.docker.com | sh

adduser --disabled-password --gecos "" deploy
usermod -aG docker deploy
mkdir -p /opt/stockflow/certs /opt/stockflow/auth && chown -R deploy:deploy /opt/stockflow

# SSH: keys only. ufw for SSH is fine; it does NOT protect Docker's published ports (80/443 are
# locked to Cloudflare inside nginx instead).
sed -i 's/^#\?PasswordAuthentication .*/PasswordAuthentication no/' /etc/ssh/sshd_config
systemctl restart ssh
ufw allow OpenSSH && ufw allow 80/tcp && ufw allow 443/tcp && ufw --force enable

# Swap: 4 GB of RAM is fully allotted. Without swap, the first start (JVM + every Flyway
# migration at once) or a memory spike gets a container OOM-killed.
fallocate -l 2G /swapfile && chmod 600 /swapfile && mkswap /swapfile && swapon /swapfile
echo '/swapfile none swap sw 0 0' >> /etc/fstab
sysctl -w vm.swappiness=10 && echo 'vm.swappiness=10' >> /etc/sysctl.conf
```

The deploy key, generated **on your machine**, not on the server:

```bash
ssh-keygen -t ed25519 -C "github-actions-deploy" -f ./stockflow_deploy -N ""
# put stockflow_deploy.pub into /home/deploy/.ssh/authorized_keys on the VPS
ssh-keyscan -H <vps-ip>          # output -> secret VPS_SSH_KNOWN_HOSTS
```

**Jaeger / Dozzle password** - one file guards both (on the VPS, as `deploy`; one line per team
member if you like):

```bash
htpasswd -cB /opt/stockflow/auth/htpasswd team      # -c only the first time
```

## 2. One-time: Cloudflare (Free plan is enough)

1. Add the domain to Cloudflare and point its nameservers there.
2. DNS: `A` records → VPS IPv4:
   - `api` → **DNS only** (grey cloud). Cloudflare Free sends Vietnamese ISPs to
     PoPs as far as Europe (measured: 13 of 20 requests), and back to a VPS in Vietnam - up to
     seconds for a trivial request. This host has no origin lock; nginx rate-limits it.
   - `jaeger`, `logs` → **proxied** (orange cloud), locked to Cloudflare's ranges.
   - No `s3`, `media` or `mail` any more (MinIO and Mailpit are gone): delete those records - nginx
     answers nothing for them.

   **No `AAAA` records.** Docker does not publish IPv6 natively; it hands IPv6 connections to a
   userland proxy that replaces the source address, so nginx would see an internal address - every
   IPv6 client in one rate-limit bucket on the DNS-only hosts, every request dropped on the
   proxied ones.
3. SSL/TLS → Overview → **Full (strict)**.
4. The certificate: a Let's Encrypt wildcard, see 2a. (The Cloudflare Origin Certificate this
   used before is trusted by Cloudflare only, so a DNS-only host cannot use it.)
5. Caching → Cache Rules: `jaeger.<domain>`, `logs.<domain>` → **Bypass cache**.
   The DNS-only host never passes through Cloudflare, so no rule applies to it.
6. Security → Bots: leave **Bot Fight Mode off**.

## 2a. One-time: the certificate

Issued by certbot's DNS-01 challenge, which works whether or not a host is proxied - no port 80,
no downtime. It lands in `certs/letsencrypt/`, which CI's rsync never touches. **It must exist
before nginx starts with this configuration**: without it `nginx -t` fails and `deploy.sh`
refuses to restart nginx.

1. Cloudflare → My Profile → API Tokens → Create Token → template **Edit zone DNS**, zone
   `<domain>` only. Never paste it anywhere but the file below.
2. On the VPS:

```bash
sudo mkdir -p /root/.secrets && sudo nano /root/.secrets/cf.ini   # dns_cloudflare_api_token = <token>
sudo chmod 600 /root/.secrets/cf.ini
sudo docker run --rm -v /opt/stockflow/certs/letsencrypt:/etc/letsencrypt -v /root/.secrets/cf.ini:/cf.ini:ro \
  certbot/dns-cloudflare certonly --dns-cloudflare --dns-cloudflare-credentials /cf.ini \
  --dns-cloudflare-propagation-seconds 30 --cert-name wildcard -d <domain> -d "*.<domain>" \
  --agree-tos -m <email> --non-interactive
sudo ls -l /opt/stockflow/certs/letsencrypt/live/wildcard/        # fullchain.pem, privkey.pem
```

3. Renewal, in **root's** crontab (`sudo crontab -e`) - the token file is root's. `renew` does
   nothing until 30 days before expiry; the reload is harmless when nothing changed:

```cron
0 3 * * * docker run --rm -v /opt/stockflow/certs/letsencrypt:/etc/letsencrypt -v /root/.secrets/cf.ini:/cf.ini:ro certbot/dns-cloudflare renew --quiet && cd /opt/stockflow && docker compose exec -T nginx nginx -s reload
```

## 3. One-time: GitHub

Settings → Environments → **New environment `vps`**. Add required reviewers there if a deploy
should wait for approval. If you set *Deployment branches* on it, allow `develop`, or the deploy
job is refused.

| Kind | Name | Value |
|---|---|---|
| secret | `VPS_HOST` | VPS IPv4 (not the domain: Cloudflare proxies the domain, not SSH) |
| secret | `VPS_USER` | `deploy` |
| secret | `VPS_SSH_KEY` | contents of `stockflow_deploy` (the private key) |
| secret | `VPS_SSH_KNOWN_HOSTS` | output of `ssh-keyscan -H <vps-ip>` |
| secret | `VPS_SSH_PORT` | optional, default 22 |
| variable | `DOMAIN` | e.g. `example.com` (only for the environment link) |
| variable | `VPS_DEPLOY_PATH` | optional, default `/opt/stockflow` |

The jobs declare their own `packages: write` / `packages: read`; no repository-wide permission
change is needed.

## 4. First deploy

1. Push to `develop` once, so CI rsyncs this directory to the server and
   pushes the first image.
   The deploy step fails at this point because `.env` does not exist yet - expected.
2. On the VPS:
   ```bash
   cd /opt/stockflow
   cp .env.example .env && chmod 600 .env
   nano .env          # every CHANGE_ME, DOMAIN, APP_IMAGE
   scripts/check-env.sh   # MISSING / EMPTY / CHANGE_ME must be gone; OPTIONAL is fine
   ```

   After any release that adds a variable, run `scripts/check-env.sh` again: the deploy copies the new
   `.env.example` but never touches `.env`.
3. Re-run the failed workflow (Actions → the run → Re-run failed jobs).

The first start is the slow one - Flyway applies every migration while the JVM warms up on two
cores. `deploy.sh` waits up to 300 s.

4. **Create the first accounts.** The database starts with no user who can sign in (security is on
   here, unlike the local profile), so nobody can obtain a token until you do this:
   ```bash
   bash scripts/create-user.sh admin admin@<domain> SYSTEM_ADMIN
   bash scripts/create-user.sh kho1  kho1@<domain>  WAREHOUSE_STAFF
   ```
   It asks for the password (12+ characters). Running it again for an existing username resets the
   password and adds the roles given. Role codes are listed at the top of the script.

### How the frontend signs in

```
POST https://api.<domain>/api/v1/identity/auth/login
{"username": "admin", "password": "..."}
-> {"success": true, "data": {"accessToken": "eyJ...", "tokenType": "Bearer", "expiresInSeconds": 28800}}
```

Send `Authorization: Bearer <accessToken>` on every call. In Swagger UI: **Authorize**, paste the
token. A token lasts 8 hours, across deploys and restarts.

### The JWT signing key (`/opt/stockflow/jwt`)

Tokens are signed with an RSA key kept in `/opt/stockflow/jwt/signing-key.pem` on the host, mounted into the
application container (`JWT_PRIVATE_KEY_PATH` in `docker-compose.yml`). Nothing to do by hand:

- `scripts/deploy.sh` creates `jwt/` if missing and gives it to the image's `stockflow` user - uid/gid **10001**,
  pinned in the Dockerfile - (mode 700, the key 600) through a throwaway root container of the same image - no sudo
  needed. The `deploy` user can therefore not read, copy or delete anything in `jwt/` itself: use the commands
  below.
- The first start after that writes a new 2048-bit key there; every later start reads it. **The first deploy that
  brings this in signs every user out once** (the old per-start key is gone); after that, deploys and restarts keep
  everyone signed in.
- CI's rsync excludes `jwt/` (`.github/workflows/build.yml`), so `--delete` never removes it. It is not in the
  database dumps either.
- Whoever has the file can sign a token for any account: never copy it off the server or into the repository.
- **Rotate** (a leaked key, say): `bash scripts/deploy.sh --rotate-jwt-key`. It removes the key through a root
  container of the running image and restarts the application, which writes a new one; everyone signs in again once.
- **Bring your own key**: `openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out signing-key.pem`, copy
  it to the server, then `bash scripts/deploy.sh --install-jwt-key signing-key.pem && shred -u signing-key.pem`. The
  key is written owner-only into `jwt/` the same way and the application restarted; everyone signs in again once.
- Both commands keep the previous key until the application is healthy with the new one; if it is not (a bad key
  file stops startup with the reason in `docker compose logs app` - it never falls back to a throwaway key), the
  previous key is put back and the application restarted with it. Neither pulls an image or runs migrations.

Check:

```bash
curl -s https://api.<domain>/oauth2/jwks                     # 200, the public signing key
curl -sI https://api.<domain>/swagger-ui.html                # 200 / 302
curl -sI https://api.<domain>/actuator/health                # 401: needs an admin token
curl -sI <PRODUCT_MEDIA_CDN_BASE_URL>/product-images/x.jpg   # 403 from S3 through CloudFront (no such image)
curl -sI <PRODUCT_MEDIA_CDN_BASE_URL>/design-renders/x       # 404 FunctionGeneratedResponse: only product-images/
curl -sI https://jaeger.<domain>                             # 401 without the password
curl -sI https://logs.<domain>                               # 401 without the password
curl -sI --resolve api.<domain>:443:<vps-ip> https://api.<domain>/oauth2/jwks   # 200, no -k: the certificate is public
curl -sk --resolve jaeger.<domain>:443:<vps-ip> https://jaeger.<domain>/   # "Empty reply": origin lock works
```

## 4a. Object storage on AWS S3

Files live in an AWS S3 bucket; the server has no object store of its own since 2026-11-18. Done once,
from a machine with the AWS CLI signed in as an account administrator:

1. **The bucket's own settings** (public access block, versioning, Object Lock with no default
   retention, lifecycle, CORS, encryption). Enabling Object Lock is irreversible.
   ```bash
   infra/aws/configure-existing-bucket.sh <bucket> <region> "https://<frontend-origin>"
   ```
   A bucket created by the stack below instead (`UseExistingBucket=false`) gets the same settings and
   needs no script. **CORS** must list every origin a browser uploads from: files are PUT straight to
   the bucket (presigned), so a deployed frontend missing from the list - the apex `https://<domain>`
   is not matched by `https://*.<domain>` - gets every upload blocked by the browser.
2. **Bucket policy, CloudFront, the application's IAM policy**: deploy `infra/aws/media-cloudfront.yaml`
   **in the bucket's region** with `BucketName=<bucket>` and `UseExistingBucket=true`. The bucket policy
   refuses plain HTTP, any presigned read of `incoming/` (unscanned uploads), any presigned write
   outside it, and signatures older than an hour.
3. **Credentials for the VPS**: an IAM user (e.g. `stockflow-vps`) with only the stack's
   `ApplicationMediaPolicyArn` attached, and one access key. Never root keys. The policy includes
   `s3:ListBucket` on purpose: without it S3 answers `HEAD` on a missing key with 403, and the health
   check and image publishing both break.
4. **`.env`**: `S3_BUCKET`, the user's keys in `S3_ACCESS_KEY` / `S3_SECRET_KEY`, `AWS_REGION=<bucket region>`
   (compose refuses any of the four missing; a wrong region makes every call and every presigned link
   fail with a redirect), `PRODUCT_MEDIA_CDN_BASE_URL=https://<CloudFrontDomainName>` (blank: the public
   gallery answers 503), and `S3_OBJECT_LOCK_ENABLED=true` only once the bucket has Object Lock.
   `S3_ENDPOINT` and `S3_PATH_STYLE` stay unset: empty and `false` mean AWS itself.
5. Deploy, then check `/actuator/health` (`objectStorage` UP with `endpoint: aws`) and that an image
   upload, its `download-url` and the public gallery work.

**Leftovers on a server that ran MinIO and Mailpit.** The first deploy of this compose file removes
both containers (`deploy.sh` runs `docker compose up -d --remove-orphans`) but never a volume. Files
uploaded while MinIO was the store are not in the bucket, and the database still names them: if they
matter, copy them across **before** that deploy, while MinIO still runs, keys unchanged
(`mc mirror local/<minio-bucket> aws/<bucket>` from an `mc` container on the compose network; copied
objects carry no SHA-256 checksum and design verification hashes them instead). After the deploy, drop
the volumes: `docker volume rm stockflow_minio-data stockflow_mailpit-data`.

## 5. Operating it

All from `/opt/stockflow`.

```bash
docker compose ps
docker stats --no-stream                   # memory per container against its limit
docker compose logs -f --tail=200 app     # or, without SSH: https://logs.<domain>
bash scripts/deploy.sh sha-1a2b3c4         # roll back / forward to any pushed tag
bash scripts/deploy.sh                     # re-apply the running tag, e.g. after editing .env
grep ^IMAGE_TAG= .env                      # what is running
```

`deploy.sh` records the running tag as `IMAGE_TAG` in `.env`, so a plain `docker compose up -d`
also uses the deployed image. It pulls only a tag that is not already on the server - CI logs the
server in to GHCR for its own run only - so rolling back to a recent tag or re-applying `.env`
works without a registry login. It keeps the running and the previous image and removes older
ones, refuses to start while another deploy holds its lock, and fails (red CI) when the nginx
configuration does not pass `nginx -t`, even though the application itself was updated.

**What a deploy restarts:** only `app` (new image). Postgres and Redis keep running and keep their
data; nginx restarts only when a file under `nginx/` changed. Every deploy has one to two minutes of downtime and **signs
every user out** (see the limits below) - tell the frontend team, or deploy less often.

**Reset the database** - wipes every row; needed to switch the demo data on or off, or to start
clean. The files in the S3 bucket, Redis and the other containers are untouched - the bucket keeps
files no row names any more.

```bash
docker compose stop app
docker compose rm -sf postgres
docker volume rm stockflow_postgres-data
bash scripts/deploy.sh                     # recreates Postgres and re-runs every migration
# then create the accounts again (scripts/create-user.sh)
```

**Database access** - Postgres is published on the VPS's **loopback only** (`127.0.0.1:5432`), so
it is invisible from the internet but reachable through SSH. On the server:
`docker compose exec postgres psql -U stockflow stockflow`. From your machine:

```bash
# then connect the client to localhost:15432 with DB_NAME / DB_USER / DB_PASSWORD from .env
ssh -N -L 15432:localhost:5432 deploy@<vps-ip>
```

In DBeaver / DataGrip, the built-in SSH tab does the same: SSH host `<vps-ip>`, user `deploy`, your
key; main tab host `localhost`, port `5432`. Use the VPS IP, not the domain - Cloudflare proxies
the domain, not SSH. The publish needs Docker >= 28 (`docker version`): older releases let hosts on
the same L2 segment reach loopback-published ports.

**Backups** - `scripts/deploy.sh` dumps the database to `backups/pre-deploy-*.dump` before every
deploy of a new tag and refuses to deploy if the dump fails (the last 10 are kept): a migration
cannot be rolled back, only restored over. Add the nightly dump below with `crontab -e` as `deploy`,
and copy `backups/` off the machine (a backup on the same disk is not a backup). Uploaded files are
not on this machine: they live in the S3 bucket, whose versioning (section 4a, step 1) keeps
overwritten and deleted files.

```cron
0 3 * * *  cd /opt/stockflow && mkdir -p backups && docker compose exec -T postgres pg_dump -U stockflow -Fc stockflow > backups/stockflow-$(date +\%F).dump && find backups -name '*.dump' -mtime +14 -delete
0 4 1 * *  cd /opt/stockflow && bash scripts/refresh-cloudflare-ips.sh --reload
```

**When the application hangs** (the container is up but the health check times out): the JVM keeps a Flight Recorder
recording of the last 6 hours (at most 200 MB, `JAVA_OPTS` in `docker-compose.yml`) inside the container, under
`/tmp`. Read it before the container is recreated - a deploy or `docker compose up -d` throws `/tmp` away; a stop or
`docker compose restart` keeps it.

```bash
docker compose stop app                    # graceful stop: the JVM writes /tmp/stockflow.jfr on exit
docker cp "$(docker compose ps -aq app)":/tmp/stockflow.jfr ./stockflow-$(date +%F-%H%M).jfr
docker compose start app
# on any machine with a JDK: jfr print --events jdk.VirtualThreadPinned,jdk.JavaMonitorWait stockflow-*.jfr
```

If the stop runs out of time and Docker kills the JVM, the file may be missing; the recording's chunks stay in the
container's `/tmp/<date>_<pid>/` directory (copy the whole directory and open its `.jfr` files the same way).

## 6. Known limits

- **Every deploy has downtime** (one application container, replaced). Users stay signed in across it: the signing
  key is persisted in `jwt/` (section "The JWT signing key").
- **CORS**: only the origins in `CORS_ALLOWED_ORIGIN_PATTERNS` (`.env`) may call the API from a
  browser. `http://localhost:*` lets the frontend team run their dev server against this backend;
  add the host a deployed frontend is served from (`https://*.<domain>` covers every subdomain) and
  run `bash scripts/deploy.sh` to apply it. A bare `*`, a missing scheme or a trailing slash stops
  the application at startup with the reason in `docker compose logs app`.
- **Client IP and rate limits (SCRUM-483)**: the application runs with `server.forward-headers-strategy=native`.
  Tomcat takes the client address from `X-Forwarded-For` only when the connection comes from a trusted proxy
  (`server.tomcat.remoteip.internal-proxies`, set from `TRUSTED_PROXIES` in `.env`; default: the private ranges, i.e.
  the compose network nginx and the application share - the application publishes no port, so only nginx can be
  on it). nginx overwrites `X-Forwarded-For` with the real client (Cloudflare's `CF-Connecting-IP`, or the
  back-office's address when it presents `BFF_ORIGIN_SECRET`), so the login and portal-activation limits key on that
  address. A request that reaches the application from anywhere else keeps its own address whatever
  `X-Forwarded-For` says, so a forged header cannot mint a new bucket. `RateLimitInterceptor` reads only
  `getRemoteAddr()`. Check after a deploy: `docker compose logs app | grep "Rate limit hit"` shows
  `identity=ip:<a client address>`, not an address inside the compose network. An empty `TRUSTED_PROXIES` trusts
  nobody and puts every client in nginx's bucket; do not set it empty.
- api has no DDoS protection or WAF in front of it - only nginx's per-address limits. Acceptable for
  a dev server; a production deployment would want an edge again. Files and product images are served
  by S3 and CloudFront, not by this machine.
- One machine: if the VPS is lost, so is everything not in an off-site backup.

## 7. Before this becomes production

`SPRING_PROFILES_ACTIVE=prod` (10% trace sampling, no SQL logging, narrower actuator), ClamAV back
in with `STOCKFLOW_UPLOAD_INSPECTION_ENABLED` removed (`docker-compose.media.yml` has the service
definition and its limits), `/actuator/` returning 404 in nginx, the JWT signing key from a real secret store (`JWT_PRIVATE_KEY`, PEM
content) rather than a file on the host, and a machine with at least 8 GB.
