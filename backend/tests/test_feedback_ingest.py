"""Synthetic tests for opt-in feedback ingestion. No live SMS or credentials."""

from __future__ import annotations

import io
import json
import os
import pickle
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch


ROOT_DIR = Path(__file__).resolve().parents[2]
if str(ROOT_DIR) not in sys.path:
    sys.path.insert(0, str(ROOT_DIR))

_TMP_DIR = Path(tempfile.mkdtemp(prefix="synthetic-feedback-"))
os.environ["FEEDBACK_LOG_DIR"] = str(_TMP_DIR)
os.environ["FEEDBACK_GCS_BUCKET"] = ""
os.environ["FEEDBACK_REJECT_NON_OKHTTP"] = "true"
os.environ["WEB_RISK_MODE"] = "off"
os.environ.setdefault("GROQ_API_KEY", "synthetic-feedback-test")


def _load_server():
    import builtins

    real_open = builtins.open
    real_exists = Path.exists

    def guarded_open(file, mode="r", *args, **kwargs):
        if str(file).endswith(".pkl"):
            return io.BytesIO(pickle.dumps({"synthetic": True}))
        return real_open(file, mode, *args, **kwargs)

    def guarded_exists(self):
        if str(self).endswith(".pkl"):
            return True
        return real_exists(self)

    with patch("builtins.open", guarded_open), patch.object(Path, "exists", guarded_exists):
        from backend.scripts import android_backend_server as server

    return server


try:
    SERVER = _load_server()
except Exception as exc:  # pragma: no cover - environment without server deps
    SERVER = None
    SERVER_IMPORT_ERROR = exc
else:
    SERVER_IMPORT_ERROR = None


class _FakeRequest:
    def __init__(self, user_agent: str = "okhttp/4.12.0") -> None:
        self.headers = {"user-agent": user_agent}
        self.client = None


def _request(**overrides):
    payload = {
        "installId": "install-12345678",
        "appVersionCode": 58,
        "appVersionName": "1.2.33",
        "sender": "VM-TEST",
        "body": "The bill date was wrong",
        "clientCreatedAt": 1_700_000_000_000,
    }
    payload.update(overrides)
    return SERVER.FeedbackRequest.model_validate(payload)


@unittest.skipIf(SERVER is None, f"server import unavailable: {SERVER_IMPORT_ERROR}")
class FeedbackIngestTests(unittest.TestCase):
    def setUp(self) -> None:
        self.log_path = _TMP_DIR / f"{self._testMethodName}.jsonl"
        if self.log_path.exists():
            self.log_path.unlink()
        SERVER.FEEDBACK_GCS_BUCKET = ""
        SERVER.FEEDBACK_LOG_FILE = self.log_path

    def _stored_lines(self) -> list[str]:
        if not self.log_path.is_file():
            return []
        return [line for line in self.log_path.read_text(encoding="utf-8").splitlines() if line.strip()]

    def test_redacts_secrets_and_drops_freeform_notes(self) -> None:
        stdout = io.StringIO()
        with patch("sys.stdout", stdout):
            response = SERVER.post_feedback(
                _request(
                    sender="+919876543210",
                    body=(
                        "OTP is 847 291. Password hunter2. CVV 123. "
                        "Visit https://user:secret@evil.example/pay?otp=999111 and example.com/a. "
                        "Mail a@b.co or name@okhdfcbank. PAN ABCDE1234F."
                    ),
                    feedbackKind="wrong_amount",
                    userNote="call me at 9876543210 about https://evil.example/note",
                    userCorrection="please fix this otp 847291",
                    clientEventId="fb_0123456789abcdef0123456789abcdef",
                    clientDecisionPolicyVersion="client_feedback_decision_v1",
                    predictedIsOtp=False,
                    predictedOtpIntent="not a real intent https://evil.example/intent",
                    predictedIsPhishing=False,
                    predictedPhishScore=0.25,
                    verdictMetadata={
                        "predictedIsPhishing": False,
                        "linkVerdictStatuses": ["MALICIOUS", "https://evil.example/status"],
                        "linkThreatTypes": ["SOCIAL_ENGINEERING"],
                        "decisionSource": "stored_verdict",
                        "url": "https://evil.example/secret",
                    },
                    firebaseUid="should-not-persist",
                ),
                _FakeRequest(),
            )
        self.assertTrue(response.ok)
        self.assertEqual(response.id, "fb_0123456789abcdef0123456789abcdef")
        lines = self._stored_lines()
        self.assertEqual(len(lines), 1)
        stored = json.loads(lines[0])
        blob = lines[0] + stdout.getvalue()
        for secret in (
            "847291",
            "847 291",
            "hunter2",
            "999111",
            "9876543210",
            "evil.example",
            "a@b.co",
            "name@okhdfcbank",
            "ABCDE1234F",
            "call me",
            "please fix",
            "should-not-persist",
            "not a real intent",
        ):
            self.assertNotIn(secret, blob, secret)
        self.assertIsNone(stored["userNote"])
        self.assertIsNone(stored["userCorrection"])
        self.assertEqual(stored["feedbackKind"], "wrong_amount")
        self.assertEqual(stored["feedbackGroup"], "review")
        self.assertTrue(stored["reviewOnly"])
        self.assertFalse(stored["learningEligible"])
        self.assertFalse(stored["phishingReplayEligible"])
        self.assertEqual(stored["clientDecisionPolicyVersion"], "client_feedback_decision_v1")
        self.assertEqual(stored["verdictMetadata"]["linkVerdictStatuses"], ["MALICIOUS"])
        self.assertEqual(stored["verdictMetadata"]["decisionSource"], "stored_verdict")
        self.assertNotIn("predictedOtpIntent", stored["verdictMetadata"])
        self.assertTrue(stored["sender"].startswith("<SENDER:"))

    def test_retry_is_idempotent_for_older_clients(self) -> None:
        request = _request(
            body="Your OTP is 847291",
            userCorrection="actually otp",
        )
        first = SERVER.post_feedback(request, _FakeRequest())
        second = SERVER.post_feedback(request, _FakeRequest())
        self.assertTrue(first.ok)
        self.assertEqual(first.id, second.id)
        self.assertTrue(first.id.startswith("fb_"))
        lines = self._stored_lines()
        self.assertEqual(len(lines), 1)
        stored = json.loads(lines[0])
        self.assertEqual(stored["feedbackKind"], "actually_otp")
        self.assertTrue(stored["learningEligible"])
        self.assertNotIn("847291", lines[0])
        self.assertIsNone(stored["userCorrection"])

    def test_review_kinds_are_not_classification_labels(self) -> None:
        for kind in ("wrong_date", "wrong_amount", "not_recurring", "missed_reminder"):
            response = SERVER.post_feedback(
                _request(
                    body=f"Synthetic report for {kind}",
                    feedbackKind=kind,
                    clientEventId=None,
                ),
                _FakeRequest(),
            )
            self.assertTrue(response.ok)
        kinds = [json.loads(line)["feedbackKind"] for line in self._stored_lines()]
        self.assertEqual(kinds, ["wrong_date", "wrong_amount", "not_recurring", "missed_reminder"])
        for line in self._stored_lines():
            row = json.loads(line)
            self.assertEqual(row["feedbackGroup"], "review")
            self.assertFalse(row["learningEligible"])
            self.assertFalse(row["otpReplayEligible"])
            self.assertFalse(row["phishingReplayEligible"])

    def test_cloud_run_without_durable_bucket_stays_queued(self) -> None:
        with patch.dict(os.environ, {"K_SERVICE": "sms-ensemble"}):
            with self.assertRaises(SERVER.HTTPException) as raised:
                SERVER.post_feedback(_request(body="Do not ack ephemeral disk"), _FakeRequest())
        self.assertEqual(raised.exception.status_code, 503)
        self.assertEqual(self._stored_lines(), [])

    def test_storage_failure_is_not_success(self) -> None:
        blocker = _TMP_DIR / f"{self._testMethodName}-blocker"
        blocker.write_text("x", encoding="utf-8")
        SERVER.FEEDBACK_LOG_FILE = blocker / "feedback.jsonl"
        with self.assertRaises(SERVER.HTTPException) as raised:
            SERVER.post_feedback(_request(body="Queued report stays queued"), _FakeRequest())
        self.assertEqual(raised.exception.status_code, 503)
        self.assertFalse((blocker / "feedback.jsonl").exists())
        self.assertNotIn("Queued report", blocker.read_text(encoding="utf-8"))

    def test_satisfaction_note_is_not_stored(self) -> None:
        response = SERVER.post_feedback(
            _request(
                sender="APP_FEEDBACK",
                body="Satisfaction score 2 of 5. Reasons: Labels are wrong. Note: my otp is 847291 and https://evil.example/n",
                feedbackKind="satisfaction_d1",
                satisfactionScore=2,
                userNote="my otp is 847291",
            ),
            _FakeRequest(),
        )
        self.assertTrue(response.ok)
        stored = json.loads(self._stored_lines()[0])
        self.assertEqual(stored["feedbackKind"], "satisfaction_d1")
        self.assertEqual(stored["feedbackGroup"], "satisfaction")
        self.assertFalse(stored["learningEligible"])
        self.assertNotIn("847291", stored["body"])
        self.assertNotIn("evil.example", stored["body"])
        self.assertNotIn("Note:", stored["body"])
        self.assertIsNone(stored["userNote"])


if __name__ == "__main__":
    unittest.main()
