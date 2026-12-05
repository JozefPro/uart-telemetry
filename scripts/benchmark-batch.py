#!/usr/bin/env python3
"""Send fixed-rate synthetic measurements and measure durable batch confirmations."""

import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
from http.client import HTTPConnection, HTTPException
import json
import math
from pathlib import Path
import secrets
from statistics import median
import threading
import time
from urllib.parse import urlsplit
import uuid


def milliseconds(values):
    if not values:
        return None
    ordered = sorted(values)
    return {
        "p50": round(1000 * median(ordered), 2),
        "p95": round(1000 * ordered[math.ceil(0.95 * len(ordered)) - 1], 2),
        "max": round(1000 * ordered[-1], 2),
    }


def sleep_until(deadline):
    remaining = deadline - time.monotonic()
    if remaining > 0:
        time.sleep(remaining)


def make_sample(anchor, index, rate):
    timestamp = anchor + timedelta(seconds=index / rate)
    return {
        "sample_id": str(uuid.uuid4()),
        "received_at": timestamp.isoformat(timespec="milliseconds").replace("+00:00", "Z"),
        "ax": 0.125, "ay": -0.25, "az": 1,
        "latitude": 0.0 if index % 2 else None,
        "longitude": 0.0 if index % 2 else None,
        "eet": "08:09:60" if index % 2 else None,
        "satellites": 5 if index % 2 else None,
    }


def run(args, target):
    # Store only synthetic rows in a historical range outside physical captures.
    anchor = datetime(2000, 1, 1, tzinfo=timezone.utc) + timedelta(seconds=secrets.randbelow(200_000_000))
    samples = [make_sample(anchor, i, args.rate) for i in range(round(args.seconds * args.rate))]
    local = threading.local()

    def upload(batch, arrival_times):
        connection = getattr(local, "connection", None)
        if connection is None:
            connection = local.connection = HTTPConnection(target.hostname, target.port or 80, timeout=args.timeout)
        expected = [sample["sample_id"] for sample in batch]
        payload = json.dumps({"measurements": batch}, separators=(",", ":")).encode()
        sent = time.monotonic()
        status, records, error = None, None, None
        try:
            connection.request("POST", "/measurements/batch", payload, {"Content-Type": "application/json"})
            response = connection.getresponse()
            status, body = response.status, response.read()
            if status == 200:
                records = json.loads(body)["records"]
                if [row["sample_id"] for row in records] != expected:
                    error = "response UUIDs differ from request order"
                elif any(type(row["id"]) is not int or row["id"] < 1 for row in records):
                    error = "response has an invalid record ID"
        except TimeoutError:
            error = "timeout"
            connection.close()
        except (OSError, HTTPException, ValueError, KeyError, TypeError) as exc:
            error = type(exc).__name__
            connection.close()
        return status, error, sent, time.monotonic(), arrival_times, records

    pending, pending_times, arrivals, futures = [], [], [], []
    with ThreadPoolExecutor(max_workers=args.workers) as executor:
        def flush():
            if pending:
                futures.append(executor.submit(upload, pending.copy(), pending_times.copy()))
                pending.clear()
                pending_times.clear()

        start = time.monotonic()
        stream_end = start + args.seconds
        for i, sample in enumerate(samples):
            due = start + i / args.rate
            if pending_times and pending_times[0] + args.flush < due:
                sleep_until(pending_times[0] + args.flush)
                flush()
            sleep_until(due)
            arrived = time.monotonic()
            if pending_times and arrived >= pending_times[0] + args.flush:
                flush()
            arrivals.append(arrived)
            pending.append(sample)
            pending_times.append(arrived)
            if len(pending) == args.batch_size:
                flush()
        if pending_times and pending_times[0] + args.flush < stream_end:
            sleep_until(pending_times[0] + args.flush)
            flush()
        sleep_until(stream_end)
        flush()
        results = [future.result() for future in futures]

    statuses, errors, batch_sizes = Counter(), Counter(), Counter()
    response_latencies, confirmation_times, sample_latencies = [], [], []
    record_ids = []
    slow_confirmations = 0
    for status, error, sent, finished, arrival_times, records in results:
        batch_sizes[len(arrival_times)] += 1
        if status is not None:
            statuses[str(status)] += 1
        if error is not None:
            errors[error] += 1
        else:
            response_latencies.append(finished - sent)
        if status == 200 and error is None:
            record_ids.extend(record["id"] for record in records)
            confirmation_times.extend([finished] * len(arrival_times))
            sample_latencies.extend(finished - arrival for arrival in arrival_times)
            if finished - sent > 3:
                slow_confirmations += len(arrival_times)

    backlog = peak_backlog = 0
    for _, change in sorted([(t, 1) for t in arrivals] + [(t, -1) for t in confirmation_times]):
        backlog += change
        peak_backlog = max(peak_backlog, backlog)

    def sample_counts(mark):
        arrived = sum(t <= mark for t in arrivals)
        confirmed = sum(t <= mark for t in confirmation_times)
        return {"arrived": arrived, "confirmed": confirmed, "backlog": arrived - confirmed}

    stream_counts = sample_counts(stream_end)
    drain = (max(0, max(confirmation_times) - stream_end)
             if len(confirmation_times) == len(samples) else None)
    summary = {
        "offered_per_second": args.rate,
        "stream_seconds": args.seconds,
        "last_arrival_seconds": round(arrivals[-1] - start, 3),
        "max_batch_size": args.batch_size,
        "max_oldest_wait_seconds": args.flush,
        "workers": args.workers,
        "socket_timeout_seconds": args.timeout,
        "submitted_samples": len(samples),
        "submitted_batches": len(results),
        "batch_sizes": batch_sizes,
        "http_statuses": statuses,
        "transport_or_response_errors": errors,
        "confirmed_samples": len(confirmation_times),
        "duplicate_record_ids": len(record_ids) - len(set(record_ids)),
        "batch_http_latency_ms": milliseconds(response_latencies),
        "sample_arrival_to_confirmation_ms": milliseconds(sample_latencies),
        "samples_in_batches_exceeding_3s_http": slow_confirmations,
        "confirmed_during_stream": stream_counts["confirmed"],
        "backlog_at_stream_end": stream_counts["backlog"],
        "peak_backlog": peak_backlog,
        "drain_seconds": None if drain is None else round(drain, 3),
        "stream_checkpoints": {
            second: sample_counts(start + second) for second in range(10, math.ceil(args.seconds), 10)
        },
        "synthetic_received_at_first": samples[0]["received_at"],
        "synthetic_received_at_last": samples[-1]["received_at"],
    }
    if args.output:
        with args.output.open("x") as output:
            json.dump({**summary, "sample_ids": [s["sample_id"] for s in samples]}, output, indent=2)
            output.write("\n")
    print(json.dumps(summary, indent=2))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--seconds", type=float, default=65)
    parser.add_argument("--rate", type=float, default=3)
    parser.add_argument("--batch-size", type=int, default=10)
    parser.add_argument("--flush", type=float, default=3)
    parser.add_argument("--workers", type=int, default=1)
    parser.add_argument("--timeout", type=float, default=60)
    parser.add_argument("--output", type=Path, help="write metrics and synthetic UUIDs to a new file")
    args = parser.parse_args()
    target = urlsplit(args.base_url)
    if target.scheme != "http" or not target.hostname or target.path not in ("", "/") or target.query:
        parser.error("base URL must be an HTTP origin")
    if not all(math.isfinite(value) and value > 0 for value in (args.seconds, args.rate, args.flush, args.timeout)):
        parser.error("seconds, rate, flush and timeout must be positive finite numbers")
    if not 1 <= args.batch_size <= 30 or args.workers < 1 or round(args.seconds * args.rate) < 1:
        parser.error("choose a batch size of 1–30, at least one worker, and at least one sample")
    run(args, target)


if __name__ == "__main__":
    main()
