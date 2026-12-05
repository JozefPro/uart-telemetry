#!/usr/bin/env bash
set -euo pipefail

die() {
    printf '%s\n' "$1" >&2
    exit 1
}

cd -- "$(dirname -- "$0")/.."
compose=(docker compose --project-name uart-telemetry --file compose.yaml)
security=$(docker info --format '{{range .SecurityOptions}}{{println .}}{{end}}')
grep -Fxq 'name=rootless' <<< "$security" || die 'Select the rootless Docker context first.'
[[ -n $("${compose[@]}" ps -q mysql) ]] || die 'Start the project MySQL service first.'

umask 077
secret_dir="$HOME/.config/uart-telemetry"
[[ ! -L "$secret_dir" && -O "$secret_dir" && $(stat -c %a -- "$secret_dir") == 700 ]] ||
    die 'The MySQL secret directory must be owned by this user with mode 0700.'
password_file="$secret_dir/mysql-api-password"
provision=$(< mysql/provision-api.sh)
if [[ ! -e "$password_file" && ! -L "$password_file" ]]; then
    "${compose[@]}" exec -T --user 0 mysql bash -c "$provision" -- check-new </dev/null
    tmp_secret=$(mktemp -- "$secret_dir/.api-password.XXXXXXXX")
    trap 'rm -f -- "$tmp_secret"' EXIT
    openssl rand -hex 32 > "$tmp_secret"
    if ! ln -T -- "$tmp_secret" "$password_file"; then
        [[ -f "$password_file" ]] || die 'Could not create the API password file.'
    fi
    rm -- "$tmp_secret"
    trap - EXIT
fi
[[ ! -L "$password_file" && -f "$password_file" && -O "$password_file" && $(stat -c %a -- "$password_file") == 600 ]] ||
    die 'The API password file must be a regular file owned by this user with mode 0600.'

cat -- "$password_file" mysql/002-measurements.sql |
    "${compose[@]}" exec -T --user 0 mysql bash -c "$provision" -- migrate

CGO_ENABLED=0 go build -mod=readonly -trimpath -o bin/measurements-api ./cmd/measurements-api
"${compose[@]}" build api
"${compose[@]}" up --detach --no-deps --wait --wait-timeout 180 api
