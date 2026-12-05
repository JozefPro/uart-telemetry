#!/usr/bin/env bash
set -euo pipefail

die() {
    printf '%s\n' "$1" >&2
    exit 1
}

root_password=$(< /run/secrets/mysql-root-password)
demo_password=$(< /run/secrets/mysql-demo-password)
[[ "$root_password" =~ ^[0-9a-f]{64}$ && "$demo_password" =~ ^[0-9a-f]{64}$ ]] ||
    die 'Expected generated MySQL passwords in the mounted secret files.'
[[ "$root_password" != "$demo_password" ]] || die 'Use distinct root and demo password files.'

mysql_root() {
    mysql --defaults-extra-file=<(printf '[client]\nuser=root\npassword=%s\n' "$root_password") \
        --protocol=SOCKET --batch --skip-column-names "$@"
}

root_hosts=$(mysql_root -e "SELECT Host FROM mysql.user WHERE User = 'root'")
[[ "$root_hosts" == localhost ]] || die 'Expected root@localhost as the only MySQL root account.'

mysql_root < /docker-entrypoint-initdb.d/001-demo-schema.sql
schema=$(mysql_root <<'SQL'
SELECT TABLE_TYPE FROM information_schema.TABLES
WHERE TABLE_SCHEMA = 'testavimas' AND TABLE_NAME = 'test_lentele';
SELECT CONCAT(COLUMN_NAME, ':', COLUMN_TYPE, ':', IS_NULLABLE, ':', COLUMN_KEY, ':', EXTRA)
FROM information_schema.COLUMNS
WHERE TABLE_SCHEMA = 'testavimas' AND TABLE_NAME = 'test_lentele'
ORDER BY ORDINAL_POSITION;
SQL
)
[[ "$schema" == $'BASE TABLE\nID:int:NO:PRI:auto_increment\nDATA:varchar(500):YES::' ]] ||
    die 'The existing demo table does not match the expected schema.'

demo_hosts=$(mysql_root -e "SELECT Host FROM mysql.user WHERE User = 'ld3_demo'")
if [[ -z "$demo_hosts" ]]; then
    # Send account DDL over the socket via stdin, without echoing any statement errors.
    if ! printf "CREATE USER IF NOT EXISTS 'ld3_demo'@'%%' IDENTIFIED BY '%s';\n" "$demo_password" |
        mysql_root >/dev/null 2>&1; then
        die 'Could not create the demo account.'
    fi
elif [[ "$demo_hosts" != '%' ]]; then
    die 'Expected ld3_demo@% as the only demo account.'
fi

if ! demo_account=$(mysql --defaults-extra-file=<(printf '[client]\nuser=ld3_demo\npassword=%s\n' "$demo_password") \
    --protocol=TCP --host=127.0.0.1 --ssl-mode=REQUIRED --batch --skip-column-names \
    -e 'SELECT CURRENT_USER()' 2>/dev/null) || [[ "$demo_account" != 'ld3_demo@%' ]]; then
    die 'Could not authenticate using the existing demo password file.'
fi

usage_grant='GRANT USAGE ON *.* TO `ld3_demo`@`%`'
table_grant='GRANT SELECT, INSERT ON `testavimas`.`test_lentele` TO `ld3_demo`@`%`'
expected_grants="$table_grant"$'\n'"$usage_grant"
demo_grants() {
    mysql_root -e "SHOW GRANTS FOR 'ld3_demo'@'%'" | LC_ALL=C sort
}

if [[ $(demo_grants) == "$usage_grant" ]]; then
    mysql_root <<'SQL'
GRANT SELECT, INSERT ON `testavimas`.`test_lentele` TO 'ld3_demo'@'%';
SQL
fi
[[ $(demo_grants) == "$expected_grants" ]] || die 'The demo account has unexpected grants.'

mysql_root -e 'SELECT VERSION() AS mysql_version'
printf '%s\n' 'Verified the demo schema, local root account, and demo table grants.'
