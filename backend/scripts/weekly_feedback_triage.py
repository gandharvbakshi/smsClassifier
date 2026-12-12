"""Read-only weekly review of opt-in reports. No raw output, training or deployment."""
from __future__ import annotations

import argparse
from collections import Counter, defaultdict
import hashlib
import json
from pathlib import Path
import re
from typing import Iterable

# Only these coarse, predeclared cues may contribute to an exported group.
CUES = {
    "link": r"<url\b|https?://|www\.|\[link",
    "code": r"<otp\b|\botp\b|one.time|verification code",
    "kyc": r"\bkyc\b|\bpan\b",
    "pressure": r"urgent|immediately|suspend|disconnect|block",
    "share": r"share|forward|tell|read out",
    "negation": r"never|do not|don't|will not",
    "utility": r"electricity|power|broadband",
    "autopay": r"pre.debit|auto.?pay|mandate|scheduled",
    "card": r"credit card|card ending",
    "due": r"due|payable",
    "receipt": r"received|successfully|debited",
    "promo": r"offer|discount|cashback",
}
AXES = {"phishing":"risk", "not_phishing":"risk", "actually_otp":"otp", "not_otp":"otp",
        "wrong_date":"reminder", "wrong_due_date":"reminder", "wrong_amount":"reminder",
        "wrong_merchant":"reminder", "not_upcoming":"reminder",
        "not_recurring":"reminder", "missed_reminder":"reminder"}

def summarize(rows: Iterable[dict]) -> dict:
    totals = Counter()
    groups = defaultdict(lambda: defaultdict(set))
    seen = set()
    for row in rows:
        kind = row.get("feedbackKind")
        if not isinstance(kind, str) or kind not in AXES:
            totals["unrecognised"] += 1
            continue
        axis = AXES[kind]
        body = str(row.get("body") or "")[:4000]
        subject = row.get("installId")
        event = row.get("clientEventId") or row.get("id")
        if not body or not isinstance(subject, str) or not subject or not isinstance(event, str) or not event:
            totals["missing_fields"] += 1
            continue
        key = hashlib.sha256((subject + "\0" + event).encode()).digest()
        if key in seen:
            totals["retries"] += 1
            continue
        seen.add(key)
        tags = tuple(k for k, pattern in CUES.items() if re.search(pattern, body, re.I))
        version = row.get("appVersionCode")
        version = version if type(version) is int and 1 <= version < 100000 else 0
        groups[axis, tags, version][subject].add(kind)
        totals["reports"] += 1
        if axis == "risk":
            prior = row.get("predictedIsPhishing")
            if type(prior) is not bool:
                totals["no_risk_verdict"] += 1
            elif prior == (kind == "phishing"):
                totals["risk_agrees"] += 1
            else:
                totals["risk_disagrees"] += 1
    review = []
    for (axis, tags, version), subjects in groups.items():
        votes = Counter(kind for kinds in subjects.values() for kind in kinds)
        conflicting = axis != "reminder" and len(votes) > 1
        if conflicting:
            totals["conflicting_groups"] += 1
        if len(subjects) < 3:
            totals["sparse_groups"] += 1
            continue
        review.append(dict(axis=axis, cues=list(tags), version=version, distinct_installs=len(subjects),
                           reports_by_kind=dict(votes),
                           action="quarantine" if conflicting else "human_review"))
    review.sort(key=lambda x:(-x["distinct_installs"], x["axis"], x["cues"], x["version"]))
    return {"counts":dict(totals), "groups":review, "automatic_changes":False}

def _records(paths):
    for path in paths:
        with path.open(encoding="utf-8") as stream:
            if path.suffix == ".jsonl":
                for line in stream:
                    if line.strip():
                        yield json.loads(line)
            else:
                rows = json.load(stream)
                yield from rows if isinstance(rows,list) else [rows]

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("exports", type=Path, nargs="+", help="Private .json/.jsonl feedback export for the review period")
    args = parser.parse_args()
    print(json.dumps(summarize(_records(args.exports)), sort_keys=True, indent=2))

if __name__ == "__main__":
    main()
