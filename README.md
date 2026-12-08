# UART Telemetry

This is an LD3 project for storing and replaying sensor telemetry from a desktop UART client.

See the [JavaFX desktop client](desktop/README.md) for the UART connection, API tunnel, and recording workflow.

## Start MySQL on the Pi

Use the Pi's rootless Docker context with Docker Compose v2. `compose.yaml` pins an
official `mysql:8.4` image by digest. If that image is missing, pull the pinned
ARM64 image before starting.

```sh
docker pull --platform=linux/arm64 "$(docker compose config --images mysql)"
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

## Deploy the measurements API on the Pi

Start the API with project MySQL healthy and Go 1.25 or newer available.

```sh
bash scripts/start-api.sh
curl --fail http://127.0.0.1:8080/readyz
```

The script applies `mysql/002-measurements.sql` to the existing MySQL instance
and verifies the `telemetry_api` account's `SELECT` and `INSERT` grants on
`telemetry.measurements`. It creates or reuses the mode `0600` file
`~/.config/uart-telemetry/mysql-api-password`, builds the Go binary and API image,
and starts the API without restarting MySQL. Keep the password file with the
database volume. Rerunning the script preserves credentials and measurements.

The API uses TLS for MySQL and relies on the isolated Compose network for server
identity. TCP port `8080` is published on Pi loopback. From macOS, open the API
tunnel and use `http://127.0.0.1:18080` as the base URL.

```sh
ssh -N -o ExitOnForwardFailure=yes -L 127.0.0.1:18080:127.0.0.1:8080 <pi-ssh-target>
```

### POST `/measurements`

Send `Content-Type: application/json` and one object with these nine keys. This
synthetic measurement includes a GPS fix.

```json
{
  "sample_id": "4e359e3b-0812-4770-a1b8-de75b8b5698d",
  "received_at": "2026-01-02T03:04:05.321Z",
  "ax": 0.125,
  "ay": -0.25,
  "az": 1.0,
  "latitude": -12.5,
  "longitude": 135.125,
  "eet": "08:09:60",
  "satellites": 5
}
```

- Generate a UUID for each packet and reuse it for retries. UUIDs are returned in
  lowercase. `received_at` is the Mac's reception time in RFC 3339 UTC with a
  `Z` suffix, exactly three fractional digits, and a year from 1000 to 9999.
- Acceleration values are finite JSON numbers in g. Coordinates are signed
  decimal degrees, with latitude from −90 to 90 and longitude from −180 to 180.
- EET is transmitted `HH:mm:ss` text and is kept verbatim, including seconds
  `60`. Satellites is an integer from 0 to 4,294,967,295.
- For `GPS=WAIT`, send `null` for `latitude`, `longitude`, `eet`, and `satellites`.
  Include acceleration as usual. A GPS fix requires all four GPS values.

The response record has the same fields plus the numeric database `id`. A new
measurement returns `201`. An identical retry returns `200` with the stored
record. Reusing the UUID with different values returns `409`.

### POST `/measurements/batch`

Send an `application/json` object of the form `{"measurements":[...]}`. Include
1–30 objects in the same nine-field format used by `POST /measurements`.
The body limit is 64 KiB. UUIDs must be unique within the request, including
when they differ only in letter case.

Success is `200` with `{"records":[...]}` after MySQL commits the transaction.
Every record has the same nine fields plus the numeric database `id`. The
records are in request order. Existing identical samples return their original
IDs. If any UUID belongs to a different measurement, the response is `409`
and the batch stores zero new rows. Validation errors return `400` before any
rows are written. After a timeout or `503`, retry with the same UUIDs and data.

The paced Pi benchmark uses one upload worker, a maximum of 10 samples per
batch, a 3-second deadline for forming a batch, and a 60-second HTTP socket
timeout. It flushes any partial batch when input ends. Run it on the Pi against
loopback, or use `--base-url http://127.0.0.1:18080` through the Mac API tunnel.

```sh
python3 scripts/benchmark-batch.py --seconds 65 --rate 3 --batch-size 10 --flush 3 --timeout 60
```

The integration test writes synthetic rows through the deployed API and checks
replays, overlapping requests, and rollback on conflicts.

```sh
UART_TELEMETRY_TEST_URL=http://127.0.0.1:8080 go test -count=1 -run TestBatchMySQL -v ./...
```

### GET `/measurements`

Returns `200` with a JSON array of records in ascending `received_at` order,
then ascending `id` for ties. An empty result is `[]`. Optional `from` and `to`
parameters filter reception time inclusively. Both use UTC timestamps ending in
`Z` and accept zero to three fractional digits. If both are given, `from` must
be at or before `to`. `limit` is an integer from 1 to 1000 and defaults to 200.
The limit selects the newest matching rows, which are then returned in ascending
order. This query requests the latest 20 rows within a one-minute window.

```text
/measurements?from=2026-01-02T03:04:00Z&to=2026-01-02T03:05:00Z&limit=20
```

### Readiness and errors

`GET /readyz` returns `200` with `{"status":"ready"}` when MySQL responds to a
ping. Endpoint errors use `{"error":"message"}`. `400` means an invalid
measurement or query. `405` means an unsupported method. The POST endpoints
return `413` when the body exceeds their limit (4 KiB for a single measurement
and 64 KiB for a batch) and `415` for an unsupported content type. A database
failure returns `503`.
