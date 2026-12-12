import json
from datetime import datetime, timedelta
from unittest.mock import Mock

import pytest

from backend.scripts import weekly_feedback_job as job

NOW = datetime(2026, 12, 14, 9, 0, tzinfo=job.IST)
PREFIX = "misclassification/events/"


def event(num, when, kind="phishing"):
    name = f"fb_{num:032x}"
    blob = Mock(size=450, time_created=when, generation=100 + num)
    blob.name = PREFIX + name + ".json"
    blob.download_as_bytes.return_value = json.dumps(dict(
        installId=f"private-install-{num}", body="private-text urgent KYC <URL:private>",
        id=name, feedbackKind=kind, serverBodyRedactionScheme="server_semantic_v4",
        appVersionCode=59, predictedIsPhishing=False,
    )).encode()
    return blob


def test_private_week_closed_interval_duplicate_and_no_identifiers():
    start, end = job.window(NOW)
    assert start.isoformat() == "2026-12-07T00:00:00+05:30"
    assert end.isoformat() == "2026-12-14T00:00:00+05:30"
    bucket = Mock()
    blobs = [event(0, start - timedelta(seconds=1)), event(1, start), event(2, start),
             event(3, end - timedelta(seconds=1), "not_phishing"), event(4, end)]
    bucket.list_blobs.return_value = blobs
    log = job.aggregate(bucket, NOW)
    assert log["reports"] == 3 and log["groups"] == 1
    bucket.blob.assert_called_once_with("feedback-review/weekly/2026-12-07.json")
    report = bucket.blob.return_value
    args, kwargs = report.upload_from_string.call_args
    assert kwargs["if_generation_match"] == 0
    assert "private" not in args[0] + str(log) and "fb_" not in args[0]
    assert json.loads(args[0])["groups"][0]["action"] == "quarantine"
    blobs[0].download_as_bytes.assert_not_called()
    blobs[-1].download_as_bytes.assert_not_called()
    blobs[2].download_as_bytes.assert_called_once_with(if_generation_match=102, timeout=10)
    class AlreadyExists(Exception):
        code = 412
    report.upload_from_string.side_effect = AlreadyExists()
    report.download_as_text.return_value = args[0]
    assert job.aggregate(bucket, NOW) == log
    report.download_as_text.return_value = "{}"
    with pytest.raises(AlreadyExists):
        job.aggregate(bucket, NOW)


def test_no_other_prefix_and_no_partial_success():
    bucket = Mock()
    with pytest.raises(ValueError):
        job.aggregate(bucket, NOW, "entitlements/")
    blob = event(1, job.window(NOW)[0])
    blob.download_as_bytes.side_effect = TimeoutError()
    bucket.list_blobs.return_value = [blob]
    with pytest.raises(TimeoutError):
        job.aggregate(bucket, NOW)
    bucket.blob.assert_not_called()


def test_excludes_unrecognised_objects_and_oversize_exports():
    bucket = Mock()
    start, _ = job.window(NOW)
    wrong = event(1, start)
    wrong.name = "entitlements/other.json"
    big = event(2, start)
    big.size = job.MAX_BYTES + 1
    bucket.list_blobs.return_value = [wrong, big]
    with pytest.raises(RuntimeError):
        job.aggregate(bucket, NOW)
    wrong.download_as_bytes.assert_not_called()
    big.download_as_bytes.assert_not_called()
    bucket.blob.assert_not_called()
