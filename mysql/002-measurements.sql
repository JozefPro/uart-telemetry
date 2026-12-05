CREATE DATABASE IF NOT EXISTS telemetry CHARACTER SET utf8mb4;

CREATE TABLE IF NOT EXISTS telemetry.measurements (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    sample_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    received_at DATETIME(3) NOT NULL,
    ax DOUBLE NOT NULL,
    ay DOUBLE NOT NULL,
    az DOUBLE NOT NULL,
    latitude DOUBLE,
    longitude DOUBLE,
    eet CHAR(8) CHARACTER SET ascii COLLATE ascii_bin,
    satellites INT UNSIGNED,
    PRIMARY KEY (id),
    UNIQUE KEY measurements_sample_id (sample_id),
    KEY measurements_history (received_at, id),
    CONSTRAINT measurements_gps CHECK (
        (latitude IS NULL AND longitude IS NULL AND eet IS NULL AND satellites IS NULL)
        OR (latitude IS NOT NULL AND longitude IS NOT NULL AND eet IS NOT NULL
            AND satellites IS NOT NULL AND latitude BETWEEN -90 AND 90
            AND longitude BETWEEN -180 AND 180)
    )
) ENGINE = InnoDB;
