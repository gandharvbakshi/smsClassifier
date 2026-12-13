"""Exercise Play's subscription response through the real HTTP and storage paths."""
import json
from datetime import datetime, timezone
from unittest.mock import Mock

import pytest
from fastapi.testclient import TestClient
from google.api_core.exceptions import PreconditionFailed

from backend.tests.test_purchase_entitlements import fake_gcs, server


FUTURE = "2099-01-01T00:00:00Z"
PAST = "2020-01-01T00:00:00Z"


@pytest.fixture
def play(server, monkeypatch):
    service = Mock()
    monkeypatch.setattr(server, "_android_publisher_service", lambda: service)
    return service.purchases.return_value.subscriptionsv2.return_value.get.return_value.execute


def verify(server, play, state="ACTIVE", expiry=FUTURE, **overrides):
    play.return_value = {
        "subscriptionState": "SUBSCRIPTION_STATE_" + state,
        "lineItems": [{"productId": "pro_yearly", "expiryTime": expiry}],
    }
    data = dict(installId="test-install-01", firebaseUid="test-user-01",
                productId="pro_yearly", productType="subs", purchaseToken="synthetic-yearly")
    response = TestClient(server.app).post("/api/purchases/verify", json={**data, **overrides})
    assert response.status_code == 200
    return response.json()


@pytest.mark.parametrize("state,expiry", [
    ("EXPIRED", PAST), ("EXPIRED", FUTURE), ("ON_HOLD", FUTURE),
    ("PAUSED", FUTURE), ("CANCELED", PAST), ("ACTIVE", PAST),
])
def test_early_loss_of_access_survives_reload_and_allows_recovery(server, play, state, expiry):
    server.start_trial(server.EntitlementRequest(installId="test-install-01", firebaseUid="test-user-01"))
    paid = verify(server, play)
    assert paid["proActive"]
    ended = verify(server, play, state, expiry)
    assert ended["status"] == "subscription_inactive"
    assert ended["validationStatus"] == "invalid"
    assert not ended["proActive"]
    assert ended["proExpiresAt"] != paid["proExpiresAt"]
    assert ended["trialStartedAt"] == paid["trialStartedAt"] and ended["trialActive"]
    for install, uid in [("test-install-01", None), ("new-install-02", "test-user-01")]:
        assert not server.get_entitlement(install, uid)["proActive"]
    assert verify(server, play, state, expiry) == ended
    assert verify(server, play)["proActive"]


@pytest.mark.parametrize("state", ["ACTIVE", "CANCELED", "IN_GRACE_PERIOD"])
def test_fresh_install_restore_and_repeat_keep_original_paid_end(server, play, state):
    first = verify(server, play, state)
    assert first["validationStatus"] == "verified" and first["proActive"]
    assert first["proExpiresAt"] == int(datetime(2099, 1, 1, tzinfo=timezone.utc).timestamp() * 1000)
    new = dict(installId="new-install-02", firebaseUid="another-uid")
    assert not server.get_entitlement("new-install-02", "another-uid")["proActive"]
    assert verify(server, play, state, **new) == first
    assert verify(server, play, state, **new) == first
    assert server.get_entitlement("new-install-02", "another-uid")["proActive"]


@pytest.mark.parametrize("state", ["PENDING", "PENDING_PURCHASE_CANCELED", "UNSPECIFIED", "UNKNOWN"])
def test_never_unlock_on_non_entitled_or_unknown_state(server, play, state):
    assert not verify(server, play, state)["proActive"]


def test_unrelated_or_uncertain_validation_cannot_remove_paid_access(server, play):
    paid = verify(server, play)
    assert verify(server, play, "EXPIRED", PAST, purchaseToken="different-token")["proActive"]
    assert verify(server, play, "EXPIRED", PAST, packageName="other.package")["proActive"]
    assert verify(server, play, "ACTIVE", None)["proActive"]
    play.side_effect = TimeoutError()
    unavailable = verify(server, play)
    assert unavailable["validationStatus"] == "unavailable"
    assert unavailable["proActive"] and unavailable["proExpiresAt"] == paid["proExpiresAt"]


def test_early_end_keeps_the_remaining_gift_and_trial(server, play):
    req = server.EntitlementRequest(installId="test-install-01", firebaseUid="test-user-01")
    server.start_trial(req)
    verify(server, play)
    gift_end = server._parse_play_timestamp_ms("2080-01-01T00:00:00Z")
    row = server._load_entitlement(req.installId, req.firebaseUid)
    row.update(grantSource="gift", giftExpiresAt=gift_end)
    server._write_entitlement(row)
    verify(server, play)
    result = verify(server, play, "ON_HOLD")
    assert result["validationStatus"] == "invalid" and result["proActive"]
    assert result["proExpiresAt"] == gift_end and result["trialActive"]
    assert server.get_entitlement(req.installId)["proExpiresAt"] == gift_end


def test_one_alias_expiring_leaves_other_purchase_intact(server, play):
    verify(server, play)
    verify(server, play, installId="new-install-02", purchaseToken="replacement-yearly")
    result = verify(server, play, "EXPIRED", PAST)
    assert result["validationStatus"] == "invalid" and result["proActive"]
    assert not server.get_entitlement("test-install-01")["proActive"]
    assert server.get_entitlement("new-install-02", "test-user-01")["proActive"]
    assert server.get_entitlement("other-install", "test-user-01")["proActive"]


def test_lifetime_grant_survives_annual_restore_and_termination(server, play):
    row = server._load_entitlement("test-install-01", "test-user-01")
    row.update(proActive=True, purchaseProductId="pro_lifetime", purchaseProductType="inapp",
               purchaseTokenHash="lifetime-hash")
    server._write_entitlement(row)
    assert verify(server, play)["proExpiresAt"] is None
    assert verify(server, play, "EXPIRED", PAST)["proActive"]
    row = server._load_entitlement("test-install-01", "test-user-01")
    assert row["purchaseTokenHash"] == "lifetime-hash" and row.get("proExpiresAt") is None


def test_late_expiry_cannot_overwrite_a_concurrent_renewal(server, play, monkeypatch):
    verify(server, play, firebaseUid=None)
    row = server._load_entitlement("test-install-01", None)
    blob = fake_gcs(server, monkeypatch)
    blob.download_as_text.return_value = json.dumps(row)
    blob.generation = 27
    blob.upload_from_string.side_effect = PreconditionFailed("replacement purchase won the race")
    play.return_value = {
        "subscriptionState": "SUBSCRIPTION_STATE_EXPIRED",
        "lineItems": [{"productId": "pro_yearly", "expiryTime": PAST}],
    }
    request = server.PurchaseVerifyRequest(installId="test-install-01", productId="pro_yearly",
                                           productType="subs", purchaseToken="synthetic-yearly")
    with pytest.raises(server.HTTPException) as failure:
        server.verify_purchase(request)
    assert failure.value.status_code == 503
    blob.upload_from_string.assert_called_once()
    assert blob.upload_from_string.call_args.kwargs["if_generation_match"] == 27
    monkeypatch.setattr(server, "_gcs_client", lambda: None)
    assert server.get_entitlement("test-install-01")["proActive"]
