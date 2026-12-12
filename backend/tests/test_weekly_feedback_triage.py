from backend.scripts.weekly_feedback_triage import summarize

def test_reports_across_redacted_senders_preserve_disputes_and_never_export_contents():
    rows = [dict(installId=f"private-{i}", sender=f"private-sender-{i}", id=f"report-{i}",
                 feedbackKind="phishing", appVersionCode=59, predictedIsPhishing=False,
                 body=f"Private User update KYC <URL:private-{i}>") for i in range(4)]
    result = summarize(rows + [rows[0], dict(rows[0], id="new",feedbackKind="not_phishing")])
    assert result["counts"]["retries"] == 1
    assert result["counts"]["risk_disagrees"] == 4
    assert result["counts"]["risk_agrees"] == 1
    assert result["groups"][0]["distinct_installs"] == 4
    assert result["groups"][0]["action"] == "quarantine"
    assert "private" not in str(result).lower()
    assert not result["automatic_changes"]

def test_one_install_and_many_variants_are_one_vote():
    rows = [dict(installId="one", id=str(i),feedbackKind="wrong_date",body="Card due tomorrow") for i in range(50)]
    assert summarize(rows)["groups"] == []
    result = summarize(rows + [dict(rows[0],installId=i) for i in ("two","three")])
    assert result["groups"][0]["reports_by_kind"] == {"wrong_date":3}
    assert result["groups"][0]["axis"] == "reminder"
    assert result["groups"][0]["action"] == "human_review"
