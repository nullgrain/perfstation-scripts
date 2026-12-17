#!/usr/bin/env bash
# Starts PerfStation on this computer only, from the directory of this script.
# The first run creates .env and a self-signed certificate there.
# For a server that other computers use, follow README.md.
set -euo pipefail
umask 077
cd -- "$(dirname -- "$0")"

# Empty in the source repository: the script builds the images. render-release.sh sets the release version.
version=0.1.0-beta.7

trap 'rm -f compose.yaml.new local/.env.new local/tls/*.new' EXIT

fail() {
    echo "$*" >&2
    exit 1
}

# Gets the compose.yaml of this release. It does not replace the file of another version.
get_compose_file() {
    if [[ ! -e compose.yaml ]]; then
        curl --fail --silent --show-error --location --output compose.yaml.new \
            "https://raw.githubusercontent.com/nullgrain/perfstation-scripts/server-v$version/deploy/compose.yaml" ||
            fail "The download of compose.yaml for PerfStation $version failed."
        mv compose.yaml.new compose.yaml
    elif ! grep -q "perfstation-backend:$version\$" compose.yaml; then
        fail "$PWD/compose.yaml is not for PerfStation $version. To upgrade, make a backup of the database, rename compose.yaml, and run this script again."
    fi
}

create_certificate() {
    local log
    if [[ -e local/tls/privkey.pem && -e local/tls/fullchain.pem ]]; then
        return
    fi
    if [[ -e local/tls/privkey.pem || -e local/tls/fullchain.pem ]]; then
        fail "$PWD/local/tls must contain both privkey.pem and fullchain.pem, or none of them."
    fi
    mkdir -p local/tls
    log=$(openssl req -x509 -newkey rsa:3072 -nodes -sha256 -days 365 \
        -subj '/CN=PerfStation' \
        -addext 'subjectAltName=DNS:localhost,IP:127.0.0.1' \
        -addext 'basicConstraints=critical,CA:FALSE' \
        -addext 'keyUsage=critical,digitalSignature,keyEncipherment' \
        -addext 'extendedKeyUsage=serverAuth' \
        -keyout local/tls/privkey.pem.new -out local/tls/fullchain.pem.new 2>&1) ||
        fail "OpenSSL did not create the certificate. The script needs OpenSSL 1.1.1 or later. $log"
    mv local/tls/privkey.pem.new local/tls/privkey.pem
    mv local/tls/fullchain.pem.new local/tls/fullchain.pem
}

first_run_setup() {
    local port=${PERFSTATION_HTTPS_PORT:-8443}
    local volume="${COMPOSE_PROJECT_NAME:-perfstation}_database"
    local answer key secret

    # New passwords do not open a database that an earlier .env created.
    if docker volume inspect "$volume" >/dev/null 2>&1; then
        fail "The Docker volume $volume exists, but $PWD/.env does not. Restore the .env file of that installation."
    fi

    # Check the port before .env stores it.
    if ! [[ "$port" =~ ^[1-9][0-9]{0,4}$ ]] || (( port > 65535 )); then
        fail "PERFSTATION_HTTPS_PORT must be a number from 1 to 65535."
    fi
    if (exec 3<>"/dev/tcp/127.0.0.1/$port") 2>/dev/null; then
        fail "Another program uses port $port. Set a different port: PERFSTATION_HTTPS_PORT=9443 bash start.sh"
    fi

    if [[ "${ACCEPT_EULA:-}" != true ]]; then
        echo "Review the PerfStation EULA: https://perfstation.com/eula"
        read -r -p "Type 'yes' to accept it: " answer || true
        [[ "$answer" == yes ]] || fail "PerfStation does not start without the acceptance of the EULA."
    fi

    create_certificate

    # An IP address, because browsers apply HSTS to all ports of a host name such as localhost.
    printf 'ACCEPT_EULA=true\nFE_URL=https://127.0.0.1:%s\nPERFSTATION_HTTPS_BIND=127.0.0.1\nPERFSTATION_HTTPS_PORT=%s\n' \
        "$port" "$port" > local/.env.new
    for key in PERFSTATION_DB_PASSWORD PERFSTATION_APP_DB_PASSWORD JWT_TOKEN JWT_TOKEN_LOGIN INGESTION_JWT_TOKEN PERFSTATION_SETUP_TOKEN; do
        secret=$(openssl rand -hex 32) || fail "OpenSSL did not create a random secret."
        printf '%s=%s\n' "$key" "$secret" >> local/.env.new
    done
    mv local/.env.new .env
}

# Waits for an answer on the published local port. FE_URL can be an address that this computer cannot reach.
wait_for_api() {
    local address
    for _ in {1..60}; do
        address=$(docker compose port fe 443 2>/dev/null) || true
        # Connect to this computer if the port is open on all addresses.
        address=${address/#0.0.0.0:/127.0.0.1:}
        address=${address/#"[::]:"/[::1]:}
        # --insecure: this request only checks that the local stack answers.
        if [[ -n "$address" ]] && info=$(curl --noproxy '*' --globoff --insecure --silent --fail --max-time 5 \
            "https://$address/api/v1/info"); then
            return
        fi
        sleep 1
    done
    fail "PerfStation did not answer. Run this command in $PWD: docker compose logs"
}

uses_self_signed_certificate() {
    local hashes
    hashes=$(docker compose exec -T fe cat /etc/perfstation/tls/fullchain.pem |
        openssl x509 -noout -subject_hash -issuer_hash) || return 1
    [[ "${hashes%%$'\n'*}" == "${hashes##*$'\n'}" ]]
}

for tool in openssl curl; do
    command -v "$tool" >/dev/null || fail "Install $tool first."
done
docker compose version >/dev/null 2>&1 || fail "Install Docker with Docker Compose first."
docker info >/dev/null 2>&1 || fail "Start Docker first."

[[ -z "$version" ]] || get_compose_file
if [[ ! -e .env ]]; then
    first_run_setup
elif [[ -n "${PERFSTATION_HTTPS_PORT:-}" ]] && ! grep -Fqx -- "PERFSTATION_HTTPS_PORT=$PERFSTATION_HTTPS_PORT" .env; then
    fail "PERFSTATION_HTTPS_PORT has an effect only on the first run. Change the port in PERFSTATION_HTTPS_PORT and FE_URL in $PWD/.env."
fi

if [[ -n "$version" ]]; then
    docker compose up -d
else
    docker compose up -d --build
fi

echo "Waiting for PerfStation ..."
info=
wait_for_api

echo
# Read the values from the container: Compose has already processed the syntax of .env.
echo "PerfStation runs at $(docker compose exec -T be printenv FE_URL)"
if uses_self_signed_certificate; then
    echo "The certificate is self-signed. The browser shows a warning until you trust it."
fi
if [[ "$info" == *'"initialized":false'* ]]; then
    token=$(docker compose exec -T be printenv PERFSTATION_SETUP_TOKEN) || true
    if [[ -n "$token" ]]; then
        echo "Create the first administrator with this setup token: $token"
    else
        echo "To create the first administrator, add PERFSTATION_SETUP_TOKEN to $PWD/.env (openssl rand -hex 32) and run this script again."
    fi
fi
