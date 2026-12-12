"""Aggregate only the previous complete IST week of v4 opt-in event objects.

Run as a private Cloud Run job. Only coarse review counts are logged. No model
is trained, published or reconfigured. Fail the job on incomplete reads.
"""
from __future__ import annotations

import json
import os
import re
import sys
from datetime import datetime, timedelta, timezone

from backend.scripts.weekly_feedback_triage import summarize

IST = timezone(timedelta(hours=5, minutes=30))
EVENT = re.compile(r"fb_[a-f0-9]{32}\.json")
MAX_LISTED = 100000
MAX_REPORTS = 10000
MAX_BYTES = 64 * 1024


def window(now):
    local = now.astimezone(IST)
    end = (local - timedelta(days=local.weekday())).replace(hour=0, minute=0, second=0, microsecond=0)
    return end - timedelta(days=7), end


def events(bucket, prefix, start, end):
    count = 0
    for i, blob in enumerate(bucket.list_blobs(prefix=prefix, page_size=500, timeout=15), 1):
        if i > MAX_LISTED:
            raise RuntimeError("listing limit")
        if not blob.name.startswith(prefix) or not EVENT.fullmatch(blob.name[len(prefix):]):
            continue
        if not start <= blob.time_created < end:
            continue
        count += 1
        if count > MAX_REPORTS or not 0 < blob.size <= MAX_BYTES:
            raise RuntimeError("report limit")
        document = json.loads(blob.download_as_bytes(if_generation_match=blob.generation, timeout=10))
        if not isinstance(document, dict) or document.get("id") != blob.name[len(prefix):-5]:
            raise ValueError("incorrect event id")
        if document.get("serverBodyRedactionScheme") != "server_semantic_v4":
            continue
        yield document


def aggregate(bucket, now, base="misclassification/"):
    if base.rstrip("/") != "misclassification":
        raise ValueError("unexpected feedback prefix")
    start, end = window(now)
    result = summarize(events(bucket, "misclassification/events/", start, end))
    result.update(week_start=start.isoformat(), week_end_exclusive=end.isoformat(), schema=1)
    name = "feedback-review/weekly/" + start.date().isoformat() + ".json"
    report = bucket.blob(name)
    payload = json.dumps(result, sort_keys=True, separators=(",", ":"))
    try:
        report.upload_from_string(payload, content_type="application/json",
                                  if_generation_match=0, timeout=15, retry=None)
    except Exception as exc:
        # An overlapping invocation may have already created this week's report.
        # No exported text or identifiers are allowed in task output.
        if getattr(exc, "code", None) != 412 or report.download_as_text(timeout=10) != payload:
            raise
    return {"message": "weekly_feedback_review", "week_start": start.date().isoformat(),
            "reports": result["counts"].get("reports", 0), "groups": len(result["groups"]),
            "automatic_changes": False}


def main():
    try:
        from google.cloud import storage
        bucket = storage.Client().bucket(os.environ["FEEDBACK_GCS_BUCKET"])
        log = aggregate(bucket, datetime.now(IST), os.environ["FEEDBACK_GCS_PREFIX"])
    except Exception as exc:
        print(json.dumps({"severity": "ERROR", "message": "weekly_feedback_failed",
                          "error_type": type(exc).__name__}), flush=True)
        return 1
    print(json.dumps(log), flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
