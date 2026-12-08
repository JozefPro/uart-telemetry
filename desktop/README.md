# UART Telemetry · LD3

This JavaFX client reads USB–UART sensor packets at 921,600 baud, 8N1, without flow control. It displays acceleration, GPS and board orientation, and sends recordings to the Go API. It uses the API over HTTP and requires no MySQL credentials.

## Connect and launch

Use JDK 25. On the first run the Maven wrapper downloads Maven and dependencies. Start the API using the [repository instructions](../README.md), then open the tunnel from your desktop. Set `PI_SSH_TARGET` to your own SSH alias or `user@host`.

```sh
PI_SSH_TARGET='user@host.example'
ssh -N -o ExitOnForwardFailure=yes -L 127.0.0.1:18080:127.0.0.1:8080 "$PI_SSH_TARGET"
```

Keep the tunnel open. In a separate terminal, from the repository root, run:

```sh
curl -fsS http://127.0.0.1:18080/readyz
cd desktop
./mvnw clean verify
./mvnw javafx:run
```

The readiness response is `{"status":"ready"}`. The client defaults to `http://127.0.0.1:18080`. Set `LD3_API_BASE_URL` when using a different API address.

## UART packet prefix

The default prefix is `SENSOR`. Set `LD3_UART_PREFIX` to the exact, case-sensitive token before the first semicolon in your firmware output. Keep your firmware's value in your local environment. For example, a device that emits the following synthetic packets uses `UNIT.7`:

```text
UNIT.7; EET=12:34:56; LAT=1230.0000 S; LON=13507.5000 E; SAT=5; AX=0.125 g; AY=-0.25 g; AZ=1.0 g
UNIT.7; GPS=WAIT; AX=0.125 g; AY=-0.25 g; AZ=1.0 g
```

```sh
LD3_UART_PREFIX='UNIT.7' LD3_API_BASE_URL='http://127.0.0.1:18080' ./mvnw javafx:run
```

## Record and read history

1. Select the USB–UART device and click **Prisijungti**. Check that the **Paketai** counter advances. Recording starts off while the live chart is available.
2. Click **Pradėti įrašymą į DB**. The client sends up to four concurrent requests, with up to ten samples per batch, a three-second flush interval and a 60-second POST deadline.
3. Click **Sustabdyti įrašymą** to stop admitting samples. Wait until **Eilėje** reaches zero and **Siuntimas baigtas** appears. **Nepatvirtinta** counts uploads whose outcome still needs verification. A timeout does not establish whether the server committed a batch.
4. Click **Nuskaityti iš DB** to show the latest recording in the current app session, even after disconnecting the board. The client requests up to the API's 1,000-row limit for the recording's reception interval and matches its UUIDs. With no recording in the current session, it shows the API's latest rows. Click **Gyvai** to return to the live view.

Recording summaries are written to `recordings/` by default. Set `LD3_RECORDINGS_DIR` to use a different local directory. Keep summaries and raw telemetry private. The GPS map uses OpenStreetMap tiles and requests tiles for the area displayed.

## Observed physical result

In the verified physical run, all **281 samples** received over **92.301 seconds** were stored and reconciled. The client confirmed 170 during intake and drained the remaining backlog in **82.57 seconds** after Stop. Continuous ingestion at 3 samples/s without growing backlog was not demonstrated.

## Third-party notices

The bundled Leaflet assets retain their [BSD 2-Clause license](src/main/resources/telemetry/desktop/ui/map/leaflet/LICENSE). The map credits OpenStreetMap contributors. The Maven Wrapper scripts retain their Apache headers. See the [wrapper license](licenses/maven-wrapper-LICENSE.txt) and [notice](licenses/maven-wrapper-NOTICE.txt).
