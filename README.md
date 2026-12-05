# UART Telemetry

This is an LD3 project for storing and replaying sensor telemetry from a desktop UART client.

## Start MySQL on the Pi

Use the Pi's rootless Docker context with Docker Compose v2. `compose.yaml` pins an
official `mysql:8.4` image by digest. If that image is missing, pull the pinned
ARM64 image before starting.

```sh
docker pull --platform=linux/arm64 "$(docker compose config --images)"
```

```sh
bash scripts/start-mysql.sh
docker compose ps mysql
```

On the first run, the script generates separate root and demo passwords at
`~/.config/uart-telemetry/mysql-root-password` and
`~/.config/uart-telemetry/mysql-demo-password`. The directory is mode `0700`
and the files are mode `0600`. The MySQL image uses the root secret to initialize
the named volume `uart-telemetry_mysql-data` and loads
`mysql/001-demo-schema.sql` on an empty data directory. The startup script then
checks the schema and provisions `ld3_demo` with `SELECT` and `INSERT` on
`testavimas.test_lentele`. Root administration uses the container's local socket.

Rerun the same startup command to verify an initialized deployment. The script
keeps the existing passwords and rows and checks the account and grants. Keep
the original password files with their volume. If a password file for an existing
volume is missing, restore the original file before running the script again.

To recreate the MySQL container while preserving its data, run
`docker compose up -d --force-recreate --wait mysql`. The named volume is
reattached to `/var/lib/mysql`. `docker compose down -v` deletes the database
volume and its rows.

## Connect from macOS

MySQL's classic port is published on Pi loopback at `127.0.0.1:3306`. Open an
SSH tunnel from the Mac and keep that terminal open while using the Python demo.

```sh
ssh -N -o ExitOnForwardFailure=yes -L 127.0.0.1:13306:127.0.0.1:3306 <pi-ssh-target>
```

Replace `<pi-ssh-target>` with the SSH destination for the Pi.

| Setting | Value |
| --- | --- |
| Host | `127.0.0.1` |
| Port | `13306` |
| User | `ld3_demo` |
| Database | `testavimas` |
| Table | `test_lentele` |

Retrieve the demo password privately over SSH. On a Mac, this copies it directly
to the clipboard for use in the local demo.

```sh
ssh <pi-ssh-target> 'cat "$HOME/.config/uart-telemetry/mysql-demo-password"' | tr -d '\n' | pbcopy
```
