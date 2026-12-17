# Run PerfStation with Docker

These files start PerfStation from the published Docker images. Each PerfStation
release creates them, so do not change them in this repository.

The files in this directory have the license of this repository. The PerfStation
images have their own license: the [PerfStation EULA](https://perfstation.com/eula).

The backend image contains the EULA of its release in `/licenses/EULA.txt`. Each image
contains the licenses of third-party components in `/licenses`, and has a list of its
components (SBOM):

```sh
docker buildx imagetools inspect ghcr.io/nullgrain/perfstation-backend:<version> --format '{{json .SBOM}}'
```

## Quick start on your computer

Requires Docker with Docker Compose, OpenSSL, and curl:

```sh
mkdir perfstation && cd perfstation
curl -fsSLO https://raw.githubusercontent.com/nullgrain/perfstation-scripts/main/deploy/start.sh
bash start.sh
```

Do not pipe the download into `bash`: the script asks you to accept the EULA.

On Windows, run these commands in a WSL 2 terminal, and turn on the WSL integration for
your distribution in Docker Desktop. PowerShell and Git Bash are not supported.

The first run downloads `compose.yaml`, creates a self-signed certificate in
`local/tls` and `.env` with random secrets, and starts PerfStation at
<https://127.0.0.1:8443>. Only this computer can connect. The script prints the setup
token for the first administrator. Later runs keep the certificate, the secrets, and
the data.

- Use another port: run `PERFSTATION_HTTPS_PORT=9443 bash start.sh` for the first run. Later,
  change `PERFSTATION_HTTPS_PORT` and `FE_URL` in `.env`.
- Accept the EULA without the question: set `ACCEPT_EULA=true` for the first run.
- Stop PerfStation and keep the data: run `docker compose down` in this directory.

Keep `.env`: the database does not open without its passwords. After you create the
first administrator, remove `PERFSTATION_SETUP_TOKEN` from `.env` and run
`docker compose up -d`.

The branch `main` contains the newest version. Each release also has a tag: to install a
specific version, replace `main` in the address with its tag, for example
`server-v0.1.0-beta.5`.

## Upgrade

1. Make a backup of the database and of `.env`.
2. Run these commands in the PerfStation directory:

   ```sh
   mv compose.yaml compose.yaml.old
   curl -fsSLO https://raw.githubusercontent.com/nullgrain/perfstation-scripts/main/deploy/start.sh
   bash start.sh
   ```

If you changed `compose.yaml`, make the same changes in the new file and run
`docker compose up -d`.

The new version changes the database. To go back to the earlier version, restore the backup.

## Use PerfStation from other computers

1. Put the certificate and the key for your host name in `local/tls/fullchain.pem` and
   `local/tls/privkey.pem`.
2. In `.env`, set `FE_URL` to the public HTTPS address, `PERFSTATION_HTTPS_BIND=0.0.0.0`,
   and `PERFSTATION_HTTPS_PORT=443`.
3. Run `docker compose up -d`.

See [Self-hosted HTTPS](https://perfstation.com/docs/deployment/https) for the
certificate, the trust on clients, and an external proxy. That guide uses the paths
`deploy/.env` and `deploy/local/tls`. Here, the files are in this directory.
