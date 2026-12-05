#!/usr/bin/env bash
set -euo pipefail

die() {
    printf '%s\n' "$1" >&2
    exit 1
}

root_password=$(< /run/secrets/mysql-root-password)
mysql_root() {
    mysql --defaults-extra-file=<(printf '[client]\nuser=root\npassword=%s\n' "$root_password") \
        --protocol=SOCKET --batch --skip-column-names "$@"
}

account=$(mysql_root -e "SELECT Host, ssl_type FROM mysql.user WHERE User = 'telemetry_api'")
if [[ "$1" == check-new ]]; then
    [[ -z "$account" ]] || die 'Restore the original API password file for the existing MySQL account.'
    exit 0
fi

IFS= read -r api_password
[[ "$api_password" =~ ^[0-9a-f]{64}$ && "$root_password" != "$api_password" ]] ||
    die 'Expected a separate generated API password.'
if [[ -n "$account" && "$account" != $'%\tANY' ]]; then
    die 'Expected only telemetry_api@% with TLS required.'
fi

mysql_root
if [[ -z "$account" ]]; then
    if ! printf "CREATE USER IF NOT EXISTS 'telemetry_api'@'%%' IDENTIFIED BY '%s' REQUIRE SSL;\n" "$api_password" |
        mysql_root >/dev/null 2>&1; then
        die 'Could not create the telemetry API account.'
    fi
fi

if ! actual=$(mysql --defaults-extra-file=<(printf '[client]\nuser=telemetry_api\npassword=%s\n' "$api_password") \
    --protocol=TCP --host=127.0.0.1 --ssl-mode=REQUIRED --batch --skip-column-names \
    -e 'SELECT CURRENT_USER()' 2>/dev/null) || [[ "$actual" != 'telemetry_api@%' ]]; then
    die 'Could not authenticate using the existing API password file.'
fi

usage_grant='GRANT USAGE ON *.* TO `telemetry_api`@`%`'
table_grant='GRANT SELECT, INSERT ON `telemetry`.`measurements` TO `telemetry_api`@`%`'
api_grants() {
    mysql_root -e "SHOW GRANTS FOR 'telemetry_api'@'%'" | LC_ALL=C sort
}
if [[ $(api_grants) == "$usage_grant" ]]; then
    mysql_root <<'SQL'
GRANT SELECT, INSERT ON `telemetry`.`measurements` TO 'telemetry_api'@'%';
SQL
fi
[[ $(api_grants) == "$table_grant"$'\n'"$usage_grant" ]] || die 'The API account has unexpected grants.'
printf '%s\n' 'Applied the measurements migration and verified the API table grants.'
