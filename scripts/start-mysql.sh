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

umask 077
secret_dir="$HOME/.config/uart-telemetry"
mkdir -p -- "$secret_dir"
[[ ! -L "$secret_dir" && -O "$secret_dir" && $(stat -c %a -- "$secret_dir") == 700 ]] ||
    die 'The MySQL secret directory must be owned by this user with mode 0700.'

volume=uart-telemetry_mysql-data
if docker volume inspect "$volume" >/dev/null 2>&1; then
    for name in mysql-root-password mysql-demo-password; do
        [[ -f "$secret_dir/$name" ]] || die "Restore $name for the existing MySQL volume before continuing."
    done
fi

tmp_secret=''
trap 'if [[ -n "$tmp_secret" ]]; then rm -f -- "$tmp_secret"; fi' EXIT
for name in mysql-root-password mysql-demo-password; do
    target="$secret_dir/$name"
    if [[ ! -e "$target" && ! -L "$target" ]]; then
        tmp_secret=$(mktemp -- "$secret_dir/.password.XXXXXXXX")
        openssl rand -hex 32 > "$tmp_secret"
        if ! ln -T -- "$tmp_secret" "$target"; then
            [[ -f "$target" ]] || die "Could not create $name."
        fi
        rm -- "$tmp_secret"
        tmp_secret=''
    fi
    [[ ! -L "$target" && -f "$target" && -O "$target" && $(stat -c %a -- "$target") == 600 ]] ||
        die "$name must be a regular file owned by this user with mode 0600."
    value=$(< "$target")
    [[ "$value" =~ ^[0-9a-f]{64}$ ]] || die "$name must contain one generated 64-digit hexadecimal password."
    unset value
done

"${compose[@]}" up --detach --wait --wait-timeout 4200 mysql
"${compose[@]}" exec --no-TTY --user 0 mysql bash -s < mysql/provision-demo.sh
