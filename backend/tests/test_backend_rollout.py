import json
from concurrent.futures import ThreadPoolExecutor
from unittest.mock import Mock

import pytest
from google.api_core.exceptions import PreconditionFailed

from backend.tests.test_purchase_entitlements import server, fake_gcs, purchase


def test_storage_timeout_never_acks_a_paid_entitlement_on_ephemeral_disk(server, monkeypatch):
    monkeypatch.setenv("K_SERVICE", "synthetic")
    blob = fake_gcs(server, monkeypatch)
    blob.upload_from_string.side_effect = TimeoutError()
    blob.download_as_text.side_effect = TimeoutError()
    with pytest.raises(server.HTTPException) as write:
        server._write_entitlement({"installId": "synthetic", "proActive": True})
    with pytest.raises(server.HTTPException) as read:
        server._read_entitlement_blob("synthetic.json")
    assert read.value.status_code == write.value.status_code == 503
    assert not list(server.FEEDBACK_LOG_DIR.glob("entitlements_*.json"))


def test_cold_verify_without_ml_and_one_concurrent_model_load(server, monkeypatch):
    assert server._MODELS is None
    mock = Mock(side_effect=[object(), object(), object()])
    monkeypatch.setattr(server, "_load_pickle", mock)
    monkeypatch.setattr(server, "_validate_play_purchase", lambda req: server.PlayValidationResult("invalid", False))
    assert server.verify_purchase(purchase(server))["validationStatus"] == "invalid"
    mock.assert_not_called()
    with ThreadPoolExecutor(8) as pool:
        calls = list(pool.map(lambda _: server._models(), range(32)))
    assert all(call is calls[0] for call in calls)
    assert mock.call_count == 3


def test_failed_load_never_publishes_partial_models(server, monkeypatch):
    mock = Mock(side_effect=[object(), ValueError(), object(), object(), object()])
    monkeypatch.setattr(server, "_load_pickle", mock)
    with pytest.raises(ValueError):
        server._models()
    assert server._MODELS is None
    assert server.health().modelsLoaded
    assert mock.call_count == 5


def test_reject_missing_state_and_unrecognised_product_or_package(server, monkeypatch):
    service = Mock()
    service.purchases.return_value.products.return_value.get.return_value.execute.return_value = {}
    monkeypatch.setattr(server, "_android_publisher_service", lambda: service)
    req = purchase(server)
    for field, value in (("packageName", "com.example.other"), ("productId", "unknown")):
        assert server._validate_play_purchase(req.model_copy(update={field: value})).valid is False
    service.purchases.assert_not_called()
    assert not server._validate_play_purchase(req).valid


def test_cloud_storage_ack_requires_durable_write_and_matching_owner(server, monkeypatch):
    blob = fake_gcs(server, monkeypatch)
    monkeypatch.setenv("K_SERVICE", "synthetic")
    req = server.FeedbackRequest(installId="synthetic-1234", appVersionCode=59,
        appVersionName="1.3.0", sender="Private Person", body="OTP <DIGITS:123456> <URL:private.example>",
        clientCreatedAt=123, clientEventId="fb_" + "1"*32, feedbackKind="wrong_due_date")
    http = Mock(headers={"user-agent": "okhttp/4.12.0 extra-private"}, client=None)
    resp = server.post_feedback(req, http)
    assert resp.ok and resp.id == req.clientEventId
    args, kwargs = blob.upload_from_string.call_args
    assert kwargs["if_generation_match"] == 0 and kwargs["timeout"] == 3
    assert not any(s in args[0] for s in ["123456", "private.example", "Private Person", "extra-private"])
    record = json.loads(args[0])
    assert record["feedbackKind"] == "wrong_date" and record["reviewOnly"]
    blob.upload_from_string.side_effect = PreconditionFailed("exists")
    blob.download_as_text.return_value = args[0]
    assert server.post_feedback(req, http) == resp
    blob.download_as_text.return_value = json.dumps(dict(record, installId="another-install"))
    with pytest.raises(server.HTTPException) as conflict:
        server.post_feedback(req, http)
    assert conflict.value.status_code == 409
    blob.upload_from_string.side_effect = TimeoutError()
    with pytest.raises(server.HTTPException) as failed:
        server.post_feedback(req, http)
    assert failed.value.status_code == 503
