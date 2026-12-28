#!/bin/sh
# Test native clients without publishing a Docker port or loading .env.
set -eu
usage() {
    echo "Usage: $0 RUNTIME_IMAGE {LIBCANABICULTARR_SO|--apple|--android|--desktop RUNNER TLS_DIR}" >&2
    exit 2
}
test "$#" -ge 2 || usage
image=$(docker image inspect --format '{{.Id}}' "$1")
client=$2
shift 2
case "$client" in
    --desktop)
        test "$#" -eq 2 && test -x "$1" && test -f "$1" || usage
        test -f "$2/loopback.pem" && test -f "$2/loopback.key" || usage
        set -- "$(realpath "$1")" "$(realpath "$2")"
        ;;
    --apple|--android) test "$#" -eq 0 || usage ;;
    *)
        test "$#" -eq 0 && test -f "$client" || usage
        library=$(realpath "$client")
        client=--linux
        ;;
esac
cd "$(dirname "$0")/../.."
compose_image() {
    APP_ENV_FILE=.env.example DB_PASSWORD=fixture REDIS_IMAGE= \
        docker compose --env-file .env.example -f compose.yaml config --images "$1"
}
postgres=$(compose_image postgres)
redis_image=$(compose_image redis)
app=
redis=
db=
trap 'exit 1' HUP INT TERM
trap '
    if [ -n "$app" ]; then docker rm -f "$app" >/dev/null || true; fi
    if [ -n "$redis" ]; then docker rm -f "$redis" >/dev/null || true; fi
    if [ -n "$db" ]; then docker rm -f "$db" >/dev/null; fi
' EXIT
export POSTGRES_PASSWORD DB_PASSWORD APP_KEY
POSTGRES_PASSWORD=$(openssl rand -hex 24)
DB_PASSWORD=$POSTGRES_PASSWORD
APP_KEY="base64:$(openssl rand -base64 32)"
db=$(docker run --rm -d --network none --tmpfs /var/lib/postgresql:size=512m \
    -e POSTGRES_DB=native_acceptance -e POSTGRES_USER=acceptance -e POSTGRES_PASSWORD \
    -e TIMESCALEDB_TELEMETRY=off "$postgres")
redis=$(docker run --rm -d --network "container:$db" --tmpfs /data:size=32m \
    "$redis_image" redis-server --bind 127.0.0.1 --save '' --appendonly no)
# Only the isolated Linux pair runs the loopback control catalog.
fixture_url=
if [ "$client" = --linux ]; then fixture_url=http://127.0.0.1:18123; fi
app=$(docker run --rm -d --network "container:$db" --tmpfs /tmp:exec,size=128m \
    --tmpfs /var/www/html/storage --tmpfs /var/www/html/bootstrap/cache \
    -e APP_ENV=testing -e APP_KEY -e APP_DEBUG=false -e APP_URL=https://127.0.0.1:18443 \
    -e APP_TRUSTED_PROXIES=127.0.0.1 -e APP_QUEUE_WORKER_ENABLED=false \
    -e APP_SCHEDULER_ENABLED=false -e APP_MQTT_WORKER_ENABLED=false \
    -e DB_CONNECTION=pgsql -e DB_HOST=127.0.0.1 -e DB_USERNAME=acceptance \
    -e DB_DATABASE=native_acceptance -e DB_PASSWORD -e CACHE_STORE=file -e REDIS_HOST=127.0.0.1 -e TZ=UTC \
    -e HOME_ASSISTANT_URL="$fixture_url" -e HOME_ASSISTANT_TOKEN="$fixture_url" -e HOME_ASSISTANT_SYNC_ENABLED=false \
    -e QUEUE_CONNECTION=sync -e SESSION_DRIVER=file -e MAIL_MAILER=array "$image")
unset POSTGRES_PASSWORD DB_PASSWORD APP_KEY

# Desktop tests use their lab's loopback certificate without changing system trust.
if [ "$client" != --desktop ]; then
    docker exec "$app" sh -ec '
        openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj /CN=127.0.0.1 \
            -addext subjectAltName=IP:127.0.0.1 -addext extendedKeyUsage=serverAuth -keyout /tmp/loopback.key -out /tmp/loopback.pem 2>/dev/null
        chown www-data /tmp/loopback.key
        ln -s /tmp/loopback.pem "/etc/ssl/certs/$(openssl x509 -in /tmp/loopback.pem -hash -noout).0"
    '
fi
if [ "$client" = --linux ]; then
    docker exec -i -u www-data "$app" sh -c 'cat > /tmp/engine.so' < "$library"
    docker exec -i -u www-data "$app" sh -c 'cat > /tmp/attachment.png' < frontend/branding/mark.png
    docker exec -i -u www-data "$app" sh -c 'cat > /tmp/docker_sync.py' < native/tests/docker_sync.py
fi
docker exec -i -u www-data "$app" sh -c 'cat > /tmp/docker_gateway.py' < native/tests/docker_gateway.py
docker exec -i -u www-data "$app" sh -c 'cat > /tmp/fixture.php' < native/tests/docker_fixture.php
for _ in $(seq 1 60); do
    if docker exec "$app" app-healthcheck >/dev/null 2>&1 && docker exec "$redis" redis-cli ping | grep -qx PONG; then
        if [ "$client" = --linux ]; then
            docker exec -u www-data "$app" python3 -EsB /tmp/docker_sync.py
        else
            python3 -B native/tests/client_sync.py "$client" "$app" "$@"
        fi
        exit 0
    fi
    sleep 1
done
echo "Disposable API failed to become ready." >&2
exit 1
