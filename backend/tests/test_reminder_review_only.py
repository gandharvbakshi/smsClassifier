import json
from backend.scripts import feedback_learning_loop as loop


def test_reminders_never_become_risk_or_otp_labels(tmp_path):
    cases = []
    for kind in sorted(loop.REMINDER_REVIEW_KINDS):
        queued = loop._queue_row(dict(
            body="A bill is due next week", feedbackKind=kind, expectedIsOtp=True,
            expectedIsPhishing=True, correctedOtpIntent="APP_LOGIN_OTP",
            clientDecisionPolicyVersion="client_feedback_decision_v1",
            verdictMetadata={"decisionSource": "stored_verdict", "raw": "discard me"},
            otpReplayEligible=True, phishingReplayEligible=True
        ))
        assert queued["feedbackGroup"] == "reminder"
        assert queued["reviewOnly"] and not queued["otpReplayEligible"] and not queued["phishingReplayEligible"]
        assert not loop._expected_values(queued)
        assert queued["verdictMetadata"] == {"decisionSource": "stored_verdict"}
        cases.append(dict(queued, accepted=True, expectedIsPhishing=True, privacyStatus="deidentified",
                          deidentifiedText="A bill is due next week", deidentifiedSender="Example"))
    assert len({case["reviewId"] for case in cases}) == len(cases)
    path = tmp_path / "accepted.jsonl"
    path.write_text("".join(json.dumps(case) + "\n" for case in cases), encoding="utf8")
    for export in [loop.export_registry_cases, loop.export_regression_cases]:
        assert export(path, tmp_path / "out.jsonl") == (0, len(cases))
