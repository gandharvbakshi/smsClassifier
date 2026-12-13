"""
FastAPI service that exposes the ensemble classification logic to Android clients.

The service combines:
  - LightGBM models (trained offline) for `is_otp` and `is_phishing`
  - Groq's `llama-3.1-8b-instant` for OTP intent when an OTP is detected but intent is unknown
  - Optional Groq second opinion for phishing via `GROQ_PHISHING_MODE` (`off` default, `veto`, `gray`)

Run locally for testing:
    uvicorn backend.scripts.android_backend_server:app --host 0.0.0.0 --port 8001 --reload
"""

from __future__ import annotations

import hashlib
import hmac
import json
import logging
import os
import re
import threading
import time
import uuid
from collections import defaultdict, deque
from contextvars import ContextVar
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Dict, List, Optional, Set, Tuple

import pickle
from dotenv import load_dotenv
from fastapi import APIRouter, FastAPI, Header, HTTPException, Request
from pydantic import BaseModel, Field
from backend.classification.classification_diagnostics import (
    build_classification_diagnostics,
    build_subject_key,
)
from backend.classification.purchase_transport import AndroidPublisherTransport
from backend.classification.provider_transport import GroqTransport, GroqTransportConfig
from backend.classification.phishing_policy import (
    _apply_phishing_policy,
    _has_strong_phishing_danger_signal,
)
from backend.classification.url_reputation import (
    UrlReputationChecker,
    has_url_reference,
    redact_url_references,
    verdicts_to_api,
)

load_dotenv()
logging.basicConfig(level=logging.INFO)
logger = logging.getLogger("sms_backend_server")


def _emit_structured_log(event: str, payload: Dict[str, Any], severity: str = "INFO") -> None:
    print(
        json.dumps(
            {"severity": severity, "message": event, **payload},
            ensure_ascii=True,
            separators=(",", ":"),
            default=str,
        ),
        flush=True,
    )


def _int_env(name: str, default: int) -> int:
    raw = os.getenv(name)
    if not raw:
        return default
    try:
        return int(raw.strip())
    except ValueError:
        logger.warning("Invalid integer env %s=%r; using default %s", name, raw, default)
        return default


def _positive_int_env(name: str, default: int) -> int:
    raw = os.getenv(name)
    if not raw:
        return default
    try:
        value = int(raw.strip())
    except ValueError:
        logger.warning("Invalid positive integer env %s=%r; using default %s", name, raw, default)
        return default
    if value <= 0:
        logger.warning("Invalid positive integer env %s=%r; using default %s", name, raw, default)
        return default
    return value


def _float_env(name: str, default: float) -> float:
    raw = os.getenv(name)
    if not raw:
        return default
    try:
        return float(raw.strip())
    except ValueError:
        logger.warning("Invalid float env %s=%r; using default %s", name, raw, default)
        return default


def _optional_int_env(name: str) -> Optional[int]:
    raw = os.getenv(name)
    if not raw:
        return None
    try:
        return int(raw.strip())
    except ValueError:
        logger.warning("Invalid integer env %s=%r; ignoring", name, raw)
        return None


def _bool_env(name: str, default: bool = False) -> bool:
    raw = os.getenv(name)
    if raw is None:
        return default
    return raw.strip().lower() in {"1", "true", "yes", "on"}


def _csv_env_set(name: str) -> Set[str]:
    raw = os.getenv(name, "")
    return {item.strip() for item in raw.split(",") if item.strip()}


def _reasoning_effort_env(name: str) -> Optional[str]:
    raw = os.getenv(name)
    if raw is None or not raw.strip():
        return None
    value = raw.strip().lower()
    if value in {"none", "default", "low", "medium", "high"}:
        return value
    raise EnvironmentError(
        f"Invalid {name}={raw!r}; expected unset, none, default, low, medium, or high."
    )

ROOT_DIR = Path(__file__).resolve().parents[1]
MODEL_DIR = ROOT_DIR / "trained_models"

VECTORIZER_PATH = MODEL_DIR / "tfidf_vectorizer.pkl"
LGB_ISOTP_PATH = MODEL_DIR / "model_isotp_lgb.pkl"
LGB_PHISH_PATH = MODEL_DIR / "model_phishing_lgb.pkl"

OTP_THRESHOLD = float(os.getenv("OTP_THRESHOLD", "0.5"))
PHISH_THRESHOLD = float(os.getenv("PHISH_THRESHOLD", "0.5"))
# Optional second opinion for phishing (default off). Eval on merged jury sample (n=100):
# LightGBM baseline beat veto/gray on F1; Groq-only was much worse than ML.
GROQ_PHISHING_MODE = os.getenv("GROQ_PHISHING_MODE", "off").strip().lower()
PHISH_GRAY_LOW = float(os.getenv("PHISH_GRAY_LOW", "0.35"))
PHISH_GRAY_HIGH = float(os.getenv("PHISH_GRAY_HIGH", "0.72"))
GROQ_MODEL = os.getenv("GROQ_INTENT_MODEL", "llama-3.1-8b-instant")
GROQ_CONNECT_TIMEOUT = _float_env("GROQ_CONNECT_TIMEOUT", 1.5)
GROQ_READ_TIMEOUT = _float_env("GROQ_READ_TIMEOUT", 6.0)
GROQ_PROVIDER_COOLDOWN_SECONDS = _float_env("GROQ_PROVIDER_COOLDOWN_SECONDS", 8.0)
GROQ_MAX_INFLIGHT_REQUESTS = _int_env("GROQ_MAX_INFLIGHT_REQUESTS", 128)
GROQ_MAX_TOKENS = _positive_int_env("GROQ_MAX_TOKENS", 256)
GROQ_REASONING_EFFORT = _reasoning_effort_env("GROQ_REASONING_EFFORT")

# Intent metadata reused from synthetic evaluation script
INTENT_LABELS = [
    "NOT_OTP",
    "APP_ACCOUNT_CHANGE_OTP",
    "APP_LOGIN_OTP",
    "BANK_OR_CARD_TXN_OTP",
    "DELIVERY_OR_SERVICE_OTP",
    "FINANCIAL_LOGIN_OTP",
    "GENERIC_APP_ACTION_OTP",
    "KYC_OR_ESIGN_OTP",
    "UPI_TXN_OR_PIN_OTP",
]

INTENT_ALIASES = {
    "GENERIC_APP_OTP": "GENERIC_APP_ACTION_OTP",
    "APP_ACTION_OTP": "GENERIC_APP_ACTION_OTP",
    "APP_ACCOUNT_OTP": "APP_ACCOUNT_CHANGE_OTP",
    "ACCOUNT_CHANGE_OTP": "APP_ACCOUNT_CHANGE_OTP",
    "UPI_OTP": "UPI_TXN_OR_PIN_OTP",
    "UPI_PIN_OTP": "UPI_TXN_OR_PIN_OTP",
    "KYC_OTP": "KYC_OR_ESIGN_OTP",
    "ESIGN_OTP": "KYC_OR_ESIGN_OTP",
    "BANK_CARD_OTP": "BANK_OR_CARD_TXN_OTP",
    "CARD_TRANSACTION_OTP": "BANK_OR_CARD_TXN_OTP",
    "FINANCIAL_APP_LOGIN_OTP": "FINANCIAL_LOGIN_OTP",
    "DELIVERY_OTP": "DELIVERY_OR_SERVICE_OTP",
}

SYSTEM_PROMPT = (
    "You are an SMS security classifier. For each message you must decide:\n"
    "1) does it contain a numeric One-Time Password (OTP)?\n"
    "2) what high-level OTP intent applies?\n"
    "3) is it a phishing attempt?\n\n"
    "Allowed intents:\n"
    "  - NOT_OTP (no usable OTP code present)\n"
    "  - APP_ACCOUNT_CHANGE_OTP (OTP for changing account details)\n"
    "  - APP_LOGIN_OTP (non-financial app login)\n"
    "  - BANK_OR_CARD_TXN_OTP (bank/card transaction approval)\n"
    "  - DELIVERY_OR_SERVICE_OTP (delivery/service verification)\n"
    "  - FINANCIAL_LOGIN_OTP (banking or trading login)\n"
    "  - GENERIC_APP_ACTION_OTP (generic in-app actions)\n"
    "  - KYC_OR_ESIGN_OTP (KYC/e-sign/document signing)\n"
    "  - UPI_TXN_OR_PIN_OTP (UPI transfers, PIN or device binding)\n\n"
    "Rules:\n"
    "- If no numeric OTP appears, set is_otp=false and otp_intent=NOT_OTP.\n"
    "- If is_otp=false you MUST return otp_intent=NOT_OTP.\n"
    "- Respond ONLY with JSON: "
    '{"is_otp": <true|false>, "otp_intent": "<label>", "is_phishing": <true|false>}.\n'
    "- No Markdown, prose, or additional keys."
)

USER_TEMPLATE = (
    "Sender: {sender}\n"
    "SMS: {sms}\n"
    "Return the JSON now."
)

TEXT_PATTERNS = [
    re.compile(pattern, re.IGNORECASE)
    for pattern in [
        r"\d",
        r"\botp\b",
        r"do not share|never share",
        r"https?://|www\.",
        r"\blogin\b|\bverify\b|\bupdate\b|\bclick\b|\bcall\b|\bshare\b",
        r"bank never asks|otp is secret|do not disclose",
        r"sms block 7007",
        r"reward|win|cashback|lottery|prize|gift",
        r"\b(trading|investment|portfolio|demat|mutual fund|stocks|NSE|BSE|Zerodha|Groww|Upstox|broker|equity|Angel One|Kotak Securities|ICICI Direct|HDFC Securities)\b",
        r"\b(social|entertainment|streaming|gaming|shopping|app login|account login)\b",
        r"\b(delivery|deliver|courier|package|order|shipment|tracking|OTP.*delivery|share.*code.*delivery)\b",
        r"\b(UPI|unified payments|PIN|device.*link|link.*device|bind.*device)\b",
        r"\b(KYC|know your customer|e-sign|esign|document.*sign|verification.*document)\b",
        r"\b(password.*reset|change.*password|update.*profile|change.*phone|change.*email|update.*contact)\b",
        r"\b(one time password|OTP|verification code|authentication code|this is your.*code|your.*code is|give.*code|share.*code|delivery code)\b",
        r"\b(INR|Rs\.?|₹)\s*\d+[.,]?\d*\b",
        r"\b(XX\d+|xxxx\d+|card.*XX|account.*XX)\b",
        r"\b(urgent|immediately|act now|expires.*soon|limited time|verify now)\b",
        r"\b(bit\.ly|tinyurl|short\.link|click.*here|verify.*link)\b",
    ]
]

SENDER_PATTERNS = [
    re.compile(r"\b(ICICI|HDFC|SBI|AXIS|KOTAK|ZERODHA|GROWW|UPSTOX|PAYTM|PHONEPE|GPAY)\b"),
    re.compile(r"\b(SWIGGY|ZOMATO|AMAZON|FLIPKART|DELHIVERY|BLUEDART)\b"),
    re.compile(r"\b(NETFLIX|SPOTIFY|INSTAGRAM|FACEBOOK|TWITTER)\b"),
    re.compile(r"^\d{10,12}$"),
]

"""
The phishing policy is imported from backend.classification.phishing_policy.
Keep the imports above, but do not duplicate the policy implementation here.
"""


class ClassifyRequest(BaseModel):
    text: str = Field(..., description="SMS text body")
    sender: Optional[str] = Field(None, description="Alphanumeric sender id or phone number")
    installId: Optional[str] = Field(None, max_length=128)
    firebaseUid: Optional[str] = Field(None, max_length=128)
    appVersionCode: Optional[int] = None
    appVersionName: Optional[str] = Field(None, max_length=64)


class LinkVerdictResponse(BaseModel):
    url: str
    host: str
    status: str
    threatTypes: List[str] = Field(default_factory=list)
    checkedAtEpochMs: Optional[int] = None
    latencyMs: float = 0.0


class ClassifyResponse(BaseModel):
    isOtp: bool
    otpIntent: str
    isPhishing: bool
    phishScore: float
    reasons: List[str]
    linkVerdicts: List[LinkVerdictResponse] = Field(default_factory=list)


class HealthResponse(BaseModel):
    status: str
    modelsLoaded: bool
    groqModel: str


class AppConfigResponse(BaseModel):
    ok: bool = True
    maintenanceMode: bool = False
    installDisabled: bool = False
    serverClassifyEnabled: bool = True
    minVersionCode: Optional[int] = None
    message: Optional[str] = None
    updateUrl: Optional[str] = None


@dataclass
class GroqSmsFullResult:
    intent: str
    is_phishing: bool
    latency_ms: float
    raw_response: Dict[str, Any]
    prompt_tokens: int = 0
    completion_tokens: int = 0


@dataclass
class PlayValidationResult:
    status: str
    valid: Optional[bool]
    product_type: Optional[str] = None
    expires_at_ms: Optional[int] = None


def _load_pickle(path: Path, label: str):
    if not path.exists():
        raise FileNotFoundError(f"{label} not found at {path}")
    with open(path, "rb") as handle:
        return pickle.load(handle)


# A cold Play verification or feedback upload should not initialise sklearn,
# scipy or LightGBM. Publish the complete tuple once, including on concurrent
# classification requests. A failed load can be retried by the next request.
_MODEL_LOCK = threading.Lock()
_MODELS = None


def _models():
    global _MODELS
    if _MODELS is None:
        with _MODEL_LOCK:
            if _MODELS is None:
                started = time.monotonic()
                _MODELS = (
                    _load_pickle(VECTORIZER_PATH, "TF-IDF vectorizer"),
                    _load_pickle(LGB_ISOTP_PATH, "LightGBM is_otp model"),
                    _load_pickle(LGB_PHISH_PATH, "LightGBM phishing model"),
                )
                _emit_structured_log("models_loaded", {
                    "elapsed_ms": round(1000 * (time.monotonic() - started)),
                })
    return _MODELS


GROQ_API_KEY = os.getenv("GROQ_API_KEY")
if not GROQ_API_KEY:
    raise EnvironmentError("GROQ_API_KEY is required to start the backend server.")

GROQ_TRANSPORT = GroqTransport(
    api_key=GROQ_API_KEY,
    model=GROQ_MODEL,
    config=GroqTransportConfig(
        connect_timeout_seconds=GROQ_CONNECT_TIMEOUT,
        read_timeout_seconds=GROQ_READ_TIMEOUT,
        cooldown_seconds=GROQ_PROVIDER_COOLDOWN_SECONDS,
        max_inflight_requests=GROQ_MAX_INFLIGHT_REQUESTS,
    ),
    clock=time.monotonic,
    log_callback=_emit_structured_log,
)

app = FastAPI(title="SMS Ensemble Backend", version="0.1.0")
api_router = APIRouter(prefix="/api")


# ---------------------------------------------------------------------------
# Misclassification feedback ingestion
#
# Endpoint:   POST /api/feedback
# Schema:     mirrors `FeedbackRequest` in the Android app
#             (com.smsclassifier.app.feedback.FeedbackUploader.kt)
#
# Storage:    JSON Lines file. By default writes to
#             `${FEEDBACK_LOG_DIR}/feedback.jsonl` (default
#             `/tmp/sms_feedback`). On Cloud Run the local FS is ephemeral, so
#             for persistence either:
#               (a) mount a Cloud Storage volume and point FEEDBACK_LOG_DIR at
#                   it (`gcsfuse` mount or Cloud Run volume mount), or
#               (b) set FEEDBACK_GCS_BUCKET (and optionally
#                   FEEDBACK_GCS_PREFIX) to upload each row as a small object,
#                   or
#               (c) replace `_persist_feedback` with a BigQuery streaming
#                   insert.
#
# Privacy:    Body content is never logged in full at INFO. We log only its
#             length and a SHA-1 hash for dedup observability.
# ---------------------------------------------------------------------------

FEEDBACK_GCS_BUCKET = os.getenv("FEEDBACK_GCS_BUCKET")
FEEDBACK_GCS_PREFIX = os.getenv("FEEDBACK_GCS_PREFIX", "misclassification/")
ENTITLEMENT_GCS_PREFIX = os.getenv("ENTITLEMENT_GCS_PREFIX", "entitlements/")
PLAY_PACKAGE_NAME = os.getenv("PLAY_PACKAGE_NAME", "com.smsclassifier.app")
ANDROID_PUBLISHER_SCOPE = "https://www.googleapis.com/auth/androidpublisher"
ADMIN_API_TOKEN = (
    os.getenv("ADMIN_API_TOKEN", "").strip()
    or os.getenv("SMS_ADMIN_TOKEN", "").strip()
)
DIAGNOSTICS_HMAC_SECRET = (
    os.getenv("DIAGNOSTICS_HMAC_SECRET", "").strip()
    or ADMIN_API_TOKEN
)
CLASSIFIER_MODEL_VERSION = (
    os.getenv("CLASSIFIER_MODEL_VERSION", "").strip()
    or os.getenv("K_REVISION", "").strip()
    or "lightgbm-policy-v1"
)
CLASSIFIER_MODEL_PATH = "+".join(
    (VECTORIZER_PATH.name, LGB_ISOTP_PATH.name, LGB_PHISH_PATH.name)
)
PRO_YEARLY_PRODUCT_ID = "pro_yearly"
PRO_LIFETIME_PRODUCT_ID = "pro_lifetime"
DEFAULT_TRIAL_DAYS = _int_env("TRIAL_DAYS", 14)
TRIAL_MS = DEFAULT_TRIAL_DAYS * 24 * 60 * 60 * 1000
TRIAL_POLICY_VERSION = os.getenv("TRIAL_POLICY_VERSION", f"trial_{DEFAULT_TRIAL_DAYS}d_v1")
PURCHASE_POLICY_VERSION = os.getenv("PURCHASE_POLICY_VERSION", "play_pro_yearly_annual_v1")
FEEDBACK_LOG_DIR_RAW = os.getenv("FEEDBACK_LOG_DIR")
# When GCS is configured, the local JSONL file is just a debug fallback.
# When GCS is NOT configured, we still write a local JSONL for development.
# Default to /tmp on Cloud Run-style targets — that's wiped on restart, which
# is fine because if no GCS_BUCKET is set the operator hasn't asked for
# durability anyway.
FEEDBACK_LOG_DIR = Path(FEEDBACK_LOG_DIR_RAW) if FEEDBACK_LOG_DIR_RAW else Path("/tmp/sms_feedback")
try:
    FEEDBACK_LOG_DIR.mkdir(parents=True, exist_ok=True)
    FEEDBACK_LOG_FILE: Optional[Path] = FEEDBACK_LOG_DIR / "feedback.jsonl"
except Exception as _exc:  # noqa: BLE001
    logger.warning("Could not create feedback log dir %s: %s", FEEDBACK_LOG_DIR, _exc)
    FEEDBACK_LOG_FILE = None
FEEDBACK_BODY_MAX_LEN = int(os.getenv("FEEDBACK_BODY_MAX_LEN", "4000"))
FEEDBACK_REJECT_NON_OKHTTP = _bool_env("FEEDBACK_REJECT_NON_OKHTTP", True)
APP_CONFIG_MAINTENANCE_MODE = _bool_env("APP_CONFIG_MAINTENANCE_MODE", False)
APP_CONFIG_SERVER_CLASSIFY_ENABLED = _bool_env("APP_CONFIG_SERVER_CLASSIFY_ENABLED", True)
APP_CONFIG_MIN_VERSION_CODE = _optional_int_env("APP_CONFIG_MIN_VERSION_CODE")
APP_CONFIG_MESSAGE = os.getenv("APP_CONFIG_MESSAGE") or None
APP_CONFIG_UPDATE_URL = os.getenv("APP_CONFIG_UPDATE_URL") or None
APP_CONFIG_BLOCKED_INSTALL_IDS = _csv_env_set("APP_CONFIG_BLOCKED_INSTALL_IDS")
APP_CONFIG_BLOCKED_INSTALL_ID_HASHES = _csv_env_set("APP_CONFIG_BLOCKED_INSTALL_ID_HASHES")
APP_CONFIG_BLOCKED_FIREBASE_UIDS = _csv_env_set("APP_CONFIG_BLOCKED_FIREBASE_UIDS")
APP_CONFIG_BLOCKED_FIREBASE_UID_HASHES = _csv_env_set("APP_CONFIG_BLOCKED_FIREBASE_UID_HASHES")
APP_CONFIG_BLOCKED_MESSAGE = (
    os.getenv("APP_CONFIG_BLOCKED_MESSAGE")
    or "SMS Classifier is paused on this phone. Please contact support if you need help."
)
CLASSIFY_RATE_LIMIT_ENABLED = _bool_env("CLASSIFY_RATE_LIMIT_ENABLED", True)
CLASSIFY_RATE_LIMIT_LOG_ONLY = _bool_env("CLASSIFY_RATE_LIMIT_LOG_ONLY", False)
CLASSIFY_INSTALL_LIMIT_PER_MINUTE = _int_env("CLASSIFY_INSTALL_LIMIT_PER_MINUTE", 300)
CLASSIFY_INSTALL_LIMIT_PER_DAY = _int_env("CLASSIFY_INSTALL_LIMIT_PER_DAY", 30000)
CLASSIFY_IP_LIMIT_PER_MINUTE = _int_env("CLASSIFY_IP_LIMIT_PER_MINUTE", 3000)
CLASSIFY_IP_LIMIT_PER_DAY = _int_env("CLASSIFY_IP_LIMIT_PER_DAY", 150000)
CLASSIFICATION_DIAGNOSTICS_ENABLED = _bool_env("CLASSIFICATION_DIAGNOSTICS_ENABLED", True)
URL_REPUTATION_CHECKER = UrlReputationChecker.from_env()
FEEDBACK_LOCK = threading.Lock()
ENTITLEMENT_LOCK = threading.Lock()
RATE_LIMIT_LOCK = threading.Lock()
CLASSIFY_RATE_BUCKETS: Dict[str, deque[float]] = defaultdict(deque)

_GCS_CLIENT = None
_ANDROID_PUBLISHER_TRANSPORT = None
ENTITLEMENT_IO_TIMEOUT = float(os.getenv("ENTITLEMENT_IO_TIMEOUT", "3"))
_PURCHASE_DEADLINE: ContextVar[Optional[float]] = ContextVar("purchase_deadline", default=None)


def _entitlement_io_timeout() -> float:
    deadline = _PURCHASE_DEADLINE.get()
    remaining = deadline - time.monotonic() if deadline is not None else ENTITLEMENT_IO_TIMEOUT
    if remaining <= 0:
        raise TimeoutError("Purchase storage budget exhausted")
    return min(ENTITLEMENT_IO_TIMEOUT, remaining)


def _gcs_client():
    global _GCS_CLIENT
    if _GCS_CLIENT is not None:
        return _GCS_CLIENT
    if not FEEDBACK_GCS_BUCKET:
        return None
    try:
        from google.cloud import storage  # type: ignore

        _GCS_CLIENT = storage.Client()
        return _GCS_CLIENT
    except Exception as exc:  # noqa: BLE001
        logger.warning("GCS client unavailable: %s", type(exc).__name__)
        return None


def _android_publisher_credentials():
    """Load Android Publisher credentials without requiring Cloud Run's runtime SA.

    Preferred production config is a Secret Manager-backed env var:
    ANDROID_PUBLISHER_CREDENTIALS_JSON=<service-account-json>.
    Local/dev can instead set ANDROID_PUBLISHER_CREDENTIALS_FILE.
    If neither is set, purchase validation is intentionally unavailable.
    """
    raw_json = os.getenv("ANDROID_PUBLISHER_CREDENTIALS_JSON", "").strip()
    file_path = os.getenv("ANDROID_PUBLISHER_CREDENTIALS_FILE", "").strip()

    if raw_json:
        from google.oauth2 import service_account  # type: ignore

        try:
            info = json.loads(raw_json)
        except json.JSONDecodeError as exc:
            raise RuntimeError("ANDROID_PUBLISHER_CREDENTIALS_JSON is not valid JSON") from exc
        return service_account.Credentials.from_service_account_info(
            info,
            scopes=[ANDROID_PUBLISHER_SCOPE],
        )

    if file_path:
        from google.oauth2 import service_account  # type: ignore

        return service_account.Credentials.from_service_account_file(
            file_path,
            scopes=[ANDROID_PUBLISHER_SCOPE],
        )

    raise RuntimeError(
        "Set ANDROID_PUBLISHER_CREDENTIALS_JSON or "
        "ANDROID_PUBLISHER_CREDENTIALS_FILE for Play purchase validation"
    )


def _android_publisher_transport():
    global _ANDROID_PUBLISHER_TRANSPORT
    if _ANDROID_PUBLISHER_TRANSPORT is None:
        from googleapiclient.discovery import build  # type: ignore

        _ANDROID_PUBLISHER_TRANSPORT = AndroidPublisherTransport(
            credentials_factory=_android_publisher_credentials,
            build_fn=build,
        )
    return _ANDROID_PUBLISHER_TRANSPORT


def _android_publisher_service():
    return _android_publisher_transport().service()


class FeedbackRejected(Exception):
    def __init__(self, status_code: int, detail: str) -> None:
        super().__init__(detail)
        self.status_code = status_code
        self.detail = detail


class FeedbackPersistError(Exception):
    pass


class FeedbackVerdictMetadata(BaseModel):
    model_config = {"extra": "ignore"}
    predictedIsOtp: Optional[bool] = None
    predictedOtpIntent: Optional[str] = None
    predictedIsPhishing: Optional[bool] = None
    predictedPhishScore: Optional[float] = None
    correctedOtpIntent: Optional[str] = None
    linkVerdictStatuses: List[str] = Field(default_factory=list)
    linkThreatTypes: List[str] = Field(default_factory=list)
    decisionSource: Optional[str] = None


class FeedbackRequest(BaseModel):
    model_config = {"extra": "ignore"}
    installId: str = Field(..., min_length=8, max_length=128)
    appVersionCode: int
    appVersionName: str
    sender: str = Field(..., max_length=256)
    body: str
    bodyRedactionScheme: str = "server_digits_v1"
    predictedIsOtp: Optional[bool] = None
    predictedOtpIntent: Optional[str] = None
    predictedIsPhishing: Optional[bool] = None
    predictedPhishScore: Optional[float] = None
    userCorrection: Optional[str] = None
    userNote: Optional[str] = None
    clientCreatedAt: int
    feedbackKind: Optional[str] = None
    correctedOtpIntent: Optional[str] = None
    satisfactionScore: Optional[int] = None
    clientEventId: Optional[str] = None
    clientDecisionPolicyVersion: Optional[str] = None
    verdictMetadata: Optional[FeedbackVerdictMetadata] = None


class FeedbackResponse(BaseModel):
    ok: bool
    id: Optional[str] = None
    error: Optional[str] = None


SERVER_FEEDBACK_REDACTION_SCHEME = "server_semantic_v4"
_FEEDBACK_EVENT_ID_RE = re.compile(r"^fb_[a-f0-9]{32}$")
_FEEDBACK_POLICY_RE = re.compile(r"^[A-Za-z0-9._-]{1,64}$")
_FEEDBACK_SCHEME_RE = re.compile(r"^[A-Za-z0-9._+\-]{1,64}$")
_FEEDBACK_TOKEN_RE = re.compile(r"^[A-Z0-9_]{1,40}$")
_FEEDBACK_PLACEHOLDER_RE = re.compile(r"<(?:URL|EMAIL|DIGITS|SENDER|SECRET|ID|IP):[^>\n]*>")
_FEEDBACK_KINDS = {
    "actually_otp",
    "not_otp",
    "phishing",
    "not_phishing",
    "other",
}
_REVIEW_ONLY_FEEDBACK_KINDS = {
    "wrong_date",
    "wrong_amount",
    "wrong_merchant",
    "not_upcoming",
    "not_recurring",
    "missed_reminder",
}
_OTP_INTENTS = {
    "NOT_OTP",
    "APP_ACCOUNT_CHANGE_OTP",
    "APP_LOGIN_OTP",
    "BANK_OR_CARD_TXN_OTP",
    "DELIVERY_OR_SERVICE_OTP",
    "FINANCIAL_LOGIN_OTP",
    "GENERIC_APP_ACTION_OTP",
    "KYC_OR_ESIGN_OTP",
    "UPI_TXN_OR_PIN_OTP",
}
_DECISION_SOURCES = {"on_device_fallback", "stored_verdict"}
_LEGACY_CORRECTION_KINDS = {
    "actually otp": "actually_otp",
    "actual otp": "actually_otp",
    "otp": "actually_otp",
    "is otp": "actually_otp",
    "not otp": "not_otp",
    "wrong otp": "not_otp",
    "no otp": "not_otp",
    "phishing": "phishing",
    "is phishing": "phishing",
    "not phishing": "not_phishing",
    "safe": "not_phishing",
    "benign": "not_phishing",
    "not scam": "not_phishing",
    "wrong date": "wrong_date",
    "wrong amount": "wrong_amount",
    "not recurring": "not_recurring",
    "missed reminder": "missed_reminder",
    "other": "other",
}


def _feedback_alpha_token(install_id: str, raw: str, length: int = 8) -> str:
    digest = hashlib.sha256(f"{install_id}:{raw}".encode("utf-8")).hexdigest()
    translated = digest.translate(str.maketrans("0123456789", "abcdefghij"))
    return translated[:length]


def _sub_outside_feedback_placeholders(text: str, pattern: re.Pattern[str], repl: Any) -> str:
    parts: List[str] = []
    cursor = 0
    for match in _FEEDBACK_PLACEHOLDER_RE.finditer(text):
        parts.append(pattern.sub(repl, text[cursor:match.start()]))
        parts.append(match.group(0))
        cursor = match.end()
    parts.append(pattern.sub(repl, text[cursor:]))
    return "".join(parts)


def _feedback_digits_token(install_id: str, raw: str) -> str:
    length = min(sum(char.isdigit() for char in raw) or len(raw), 32)
    return f"<DIGITS:{length}:{_feedback_alpha_token(install_id, raw)}>"


def _redact_feedback_body(body: str, install_id: str) -> str:
    """Replace links, OTPs, and other secrets with non-replayable tokens."""

    def redact_url(raw: str) -> str:
        trimmed = raw.rstrip(".,;:!?)]}'\"")
        suffix = raw[len(trimmed):]
        return f"<URL:u{_feedback_alpha_token(install_id, trimmed or raw)}>{suffix}"

    # Do not trust text inside client-supplied redaction markers.
    text = _FEEDBACK_PLACEHOLDER_RE.sub(
        lambda m: "<" + m[0].split(":", 1)[0][1:] + ":" + _feedback_alpha_token(install_id, m[0]) + ">",
        body or "",
    )
    text = re.sub(r"(?i)\b[a-z][a-z0-9+.-]{1,16}://\S+", lambda match: redact_url(match.group(0)), text)
    text = redact_url_references(text, redact_url)

    def secret_repl(match: re.Match[str]) -> str:
        return (
            f"{match.group(1)}{match.group(2)}"
            f"<SECRET:{_feedback_alpha_token(install_id, match.group(3))}>"
        )

    text = _sub_outside_feedback_placeholders(
        text,
        re.compile(
            r"(?i)\b(password|passwd|pwd|passcode|pin|cvv|cvc|secret|api[\s_-]?key|token)\b"
            r"(\s*[:=\-]?\s*)([A-Za-z0-9@#$%^&*._+/=-]{3,64})"
        ),
        secret_repl,
    )

    def labeled_otp_repl(match: re.Match[str]) -> str:
        raw = match.group(1)
        prefix = match.group(0)[: match.start(1) - match.start(0)]
        return prefix + _feedback_digits_token(install_id, raw)

    text = _sub_outside_feedback_placeholders(
        text,
        re.compile(
            r"(?i)\b(?:otp|o\.t\.p|one[\s-]?time(?:[\s-](?:password|pin|code))?)\b"
            r"(?:\s+[a-z]{1,12}){0,4}\s*[:=\-]?\s*(\d{3,8}(?:[\s.\-]\d{2,8})?)"
        ),
        labeled_otp_repl,
    )
    text = _sub_outside_feedback_placeholders(
        text,
        re.compile(r"(?i)\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}\b"),
        lambda match: f"<EMAIL:{_feedback_alpha_token(install_id, match.group(0))}>",
    )
    text = _sub_outside_feedback_placeholders(
        text,
        re.compile(r"(?i)\b[a-z0-9._-]{2,}@[a-z]{2,}\b"),
        lambda match: f"<ID:{_feedback_alpha_token(install_id, match.group(0))}>",
    )
    text = _sub_outside_feedback_placeholders(
        text,
        re.compile(r"\b[A-Z]{5}\d{4}[A-Z]\b"),
        lambda match: f"<ID:{_feedback_alpha_token(install_id, match.group(0))}>",
    )
    text = _sub_outside_feedback_placeholders(
        text,
        re.compile(r"(?i)\bbearer\s+[A-Za-z0-9\-._~+/]+=*"),
        lambda match: f"<SECRET:{_feedback_alpha_token(install_id, match.group(0))}>",
    )
    text = _sub_outside_feedback_placeholders(
        text,
        re.compile(r"\beyJ[A-Za-z0-9_\-]{10,}\.[A-Za-z0-9_\-]{10,}\.[A-Za-z0-9_\-]{5,}"),
        lambda match: f"<SECRET:{_feedback_alpha_token(install_id, match.group(0))}>",
    )
    text = _sub_outside_feedback_placeholders(
        text,
        re.compile(r"(?<!\d)\d{3}[\s.\-]\d{3}(?!\d)"),
        lambda match: _feedback_digits_token(install_id, match.group(0)),
    )
    text = _sub_outside_feedback_placeholders(
        text,
        re.compile(r"\b[a-fA-F0-9]{32,}\b"),
        lambda match: f"<SECRET:{_feedback_alpha_token(install_id, match.group(0))}>",
    )
    text = _sub_outside_feedback_placeholders(
        text,
        re.compile(r"\b(?:\d{1,3}\.){3}\d{1,3}\b"),
        lambda match: f"<IP:{_feedback_alpha_token(install_id, match.group(0))}>",
    )
    return _sub_outside_feedback_placeholders(
        text,
        re.compile(r"\d{4,}"),
        lambda match: _feedback_digits_token(install_id, match.group(0)),
    )


def _redact_feedback_sender(sender: str, install_id: str) -> str:
    trimmed = re.sub(r"[\x00-\x1f]", "", sender or "").strip()
    if not trimmed:
        return "UNKNOWN"
    return f"<SENDER:{_feedback_alpha_token(install_id, trimmed)}>"


def _feedback_contains_sensitive_leak(text: str) -> bool:
    visible = _FEEDBACK_PLACEHOLDER_RE.sub(" ", text)
    if "://" in visible or has_url_reference(visible):
        return True
    if re.search(r"(?i)\b(?:https?|hxxps?)://|\bwww\.", visible):
        return True
    if re.search(r"(?i)\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}\b", visible):
        return True
    if re.search(r"(?i)\b[a-z0-9._-]{2,}@[a-z]{2,}\b", visible):
        return True
    if re.search(r"(?<!\d)\d{3}[\s.\-]\d{3}(?!\d)", visible):
        return True
    if re.search(r"\d{4,}", visible):
        return True
    labeled = re.compile(
        r"(?i)\b(?:password|passwd|pwd|passcode|pin|cvv|cvc|secret|api[\s_-]?key|token)\b"
        r"\s*[:=]?\s*([A-Za-z0-9@#$%^&*._+/=-]{3,64})"
    )
    ordinary = {"cvv", "cvc", "pin", "otp", "pan", "upi", "mail", "visit", "password"}
    for match in labeled.finditer(visible):
        value = match.group(1)
        if any(char.isdigit() for char in value) or any(char in "@#$%^&*+_/=-" for char in value):
            return True
        if value.lower() not in ordinary and len(value) >= 8:
            return True
    return False


def _accepted_feedback_kind(value: Optional[str]) -> Optional[str]:
    if not isinstance(value, str):
        return None
    token = re.sub(r"[^a-z0-9]+", "_", value.strip().lower()).strip("_")
    if token == "wrong_due_date":
        return "wrong_date"
    if token in _FEEDBACK_KINDS or token in _REVIEW_ONLY_FEEDBACK_KINDS:
        return token
    if re.fullmatch(r"satisfaction_[a-z0-9]{1,16}", token):
        return token
    return None


def _legacy_feedback_kind(value: Optional[str]) -> Optional[str]:
    if not isinstance(value, str):
        return None
    phrase = re.sub(r"[^a-z0-9]+", " ", value.strip().lower()).strip()
    return _LEGACY_CORRECTION_KINDS.get(phrase)


def _clean_feedback_intent(value: Optional[str]) -> Optional[str]:
    if isinstance(value, str) and value in _OTP_INTENTS:
        return value
    return None


def _clean_feedback_score(value: Any) -> Optional[float]:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    number = float(value)
    if number != number or number in (float("inf"), float("-inf")):
        return None
    if number < 0.0 or number > 1.0:
        return None
    return number


def _clean_token_list(values: Any) -> List[str]:
    if not isinstance(values, list):
        return []
    cleaned: List[str] = []
    for item in values:
        if isinstance(item, str) and _FEEDBACK_TOKEN_RE.fullmatch(item) and item not in cleaned:
            cleaned.append(item)
        if len(cleaned) >= 8:
            break
    return cleaned


def _strip_feedback_note(body: str, kind: Optional[str]) -> str:
    if (kind or "").startswith("satisfaction_") or body.startswith("Satisfaction score"):
        return re.sub(r"(?is)\s*\.?\s*Note:.*$", "", body).strip()
    return body


def _stable_feedback_event_id(
    request: FeedbackRequest,
    install_id: str,
    kind: Optional[str],
    redacted_body: str,
) -> str:
    supplied = (request.clientEventId or "").strip().lower()
    if _FEEDBACK_EVENT_ID_RE.fullmatch(supplied):
        return supplied
    material = "\n".join(
        (
            install_id,
            str(int(request.clientCreatedAt)),
            kind or "",
            str(int(request.appVersionCode)),
            hashlib.sha256(redacted_body.encode("utf-8")).hexdigest(),
        )
    )
    return "fb_" + hashlib.sha256(material.encode("utf-8")).hexdigest()[:32]


def _feedback_group(kind: Optional[str]) -> str:
    if kind in _REVIEW_ONLY_FEEDBACK_KINDS:
        return "review"
    if kind in _FEEDBACK_KINDS:
        return "classification"
    if kind and kind.startswith("satisfaction_"):
        return "satisfaction"
    return "review"


def _compact_verdict(metadata: FeedbackVerdictMetadata, request: FeedbackRequest) -> Optional[Dict[str, Any]]:
    decision_source = metadata.decisionSource if metadata.decisionSource in _DECISION_SOURCES else None
    verdict: Dict[str, Any] = {
        "predictedIsOtp": request.predictedIsOtp if request.predictedIsOtp is not None else metadata.predictedIsOtp,
        "predictedOtpIntent": _clean_feedback_intent(request.predictedOtpIntent)
        or _clean_feedback_intent(metadata.predictedOtpIntent),
        "predictedIsPhishing": request.predictedIsPhishing
        if request.predictedIsPhishing is not None
        else metadata.predictedIsPhishing,
        "predictedPhishScore": _clean_feedback_score(request.predictedPhishScore)
        if request.predictedPhishScore is not None
        else _clean_feedback_score(metadata.predictedPhishScore),
        "correctedOtpIntent": _clean_feedback_intent(request.correctedOtpIntent)
        or _clean_feedback_intent(metadata.correctedOtpIntent),
        "linkVerdictStatuses": _clean_token_list(metadata.linkVerdictStatuses),
        "linkThreatTypes": _clean_token_list(metadata.linkThreatTypes),
        "decisionSource": decision_source,
    }
    compact = {
        key: value
        for key, value in verdict.items()
        if value is not None and value != [] and value != ""
    }
    return compact or None


def _build_feedback_record(request: FeedbackRequest, http_request: Request) -> Dict[str, Any]:
    if request.appVersionCode < 0 or request.clientCreatedAt < 0:
        raise FeedbackRejected(400, "invalid feedback metadata")
    raw_body = request.body or ""
    if len(raw_body) > FEEDBACK_BODY_MAX_LEN * 2:
        raise FeedbackRejected(413, "body too long")
    install_id = re.sub(r"[\s\x00-\x1f]", "", request.installId or "")
    if not 8 <= len(install_id) <= 128 or re.search(r"(?i)(://|@)", install_id):
        raise FeedbackRejected(400, "invalid install id")
    kind = _accepted_feedback_kind(request.feedbackKind) or _legacy_feedback_kind(request.userCorrection)
    body = _strip_feedback_note(raw_body, kind)
    body = _redact_feedback_body(body, install_id).strip()[:FEEDBACK_BODY_MAX_LEN]
    if not body:
        raise FeedbackRejected(400, "body must not be empty")
    if _feedback_contains_sensitive_leak(body):
        raise FeedbackRejected(400, "body failed privacy validation")
    sender = _redact_feedback_sender(request.sender or "", install_id)
    if _feedback_contains_sensitive_leak(sender):
        raise FeedbackRejected(400, "sender failed privacy validation")
    version_name = re.sub(r"[^A-Za-z0-9._+\-() ]", "", request.appVersionName or "").strip()[:32] or "unknown"
    scheme = request.bodyRedactionScheme if _FEEDBACK_SCHEME_RE.fullmatch(request.bodyRedactionScheme or "") else "untrusted"
    policy_version = (request.clientDecisionPolicyVersion or "").strip()
    if not _FEEDBACK_POLICY_RE.fullmatch(policy_version):
        policy_version = ""
    raw_score = request.satisfactionScore
    score = raw_score if type(raw_score) is int and 1 <= raw_score <= 5 else None
    metadata = request.verdictMetadata or FeedbackVerdictMetadata()
    verdict = _compact_verdict(metadata, request)
    group = _feedback_group(kind)
    learning_eligible = group == "classification"
    review_only = group == "review"
    phishing_replay = bool(
        learning_eligible and not re.search(r"<URL:[^>]+>", body, re.IGNORECASE)
    )
    event_id = _stable_feedback_event_id(request, install_id, kind, body)
    received_at = int(time.time() * 1000)
    body_hash = hashlib.sha1(body.encode("utf-8")).hexdigest()[:16]
    user_agent = "okhttp" if "okhttp" in http_request.headers.get("user-agent", "").lower() else "other"
    return {
        "id": event_id,
        "received_at": received_at,
        "client_user_agent": user_agent,
        "body_hash": body_hash,
        "installId": install_id,
        "appVersionCode": int(request.appVersionCode),
        "appVersionName": version_name,
        "sender": sender,
        "body": body,
        "bodyRedactionScheme": scheme,
        "clientBodyRedactionScheme": scheme,
        "serverBodyRedactionScheme": SERVER_FEEDBACK_REDACTION_SCHEME,
        "effectiveBodyRedactionScheme": f"{scheme}+{SERVER_FEEDBACK_REDACTION_SCHEME}",
        "predictedIsOtp": None if verdict is None else verdict.get("predictedIsOtp"),
        "predictedOtpIntent": None if verdict is None else verdict.get("predictedOtpIntent"),
        "correctedOtpIntent": None if verdict is None else verdict.get("correctedOtpIntent"),
        "predictedIsPhishing": None if verdict is None else verdict.get("predictedIsPhishing"),
        "predictedPhishScore": None if verdict is None else verdict.get("predictedPhishScore"),
        "userCorrection": None,
        "userNote": None,
        "clientCreatedAt": int(request.clientCreatedAt),
        "feedbackKind": kind,
        "satisfactionScore": score,
        "clientEventId": event_id,
        "clientDecisionPolicyVersion": policy_version or None,
        "verdictMetadata": verdict,
        "feedbackGroup": group,
        "reviewOnly": review_only,
        "learningEligible": learning_eligible,
        "otpReplayEligible": False,
        "phishingReplayEligible": phishing_replay,
        "retentionClass": "raw_feedback" if learning_eligible else "review_only",
    }


def _feedback_blob_name(event_id: str) -> str:
    safe = re.sub(r"[^a-z0-9_\-]", "", event_id.lower())
    return f"{FEEDBACK_GCS_PREFIX.rstrip('/')}/events/{safe}.json"


def _read_local_feedback_unlocked(event_id: str) -> Optional[Dict[str, Any]]:
    path = FEEDBACK_LOG_FILE
    if path is None or not path.is_file():
        return None
    found: Optional[Dict[str, Any]] = None
    with open(path, "r", encoding="utf-8") as handle:
        for raw in handle:
            line = raw.strip()
            if not line:
                continue
            try:
                row = json.loads(line)
            except json.JSONDecodeError:
                continue
            if isinstance(row, dict) and (row.get("id") == event_id or row.get("clientEventId") == event_id):
                found = row
    return found


def _append_local_feedback_unlocked(record: Dict[str, Any]) -> bool:
    path = FEEDBACK_LOG_FILE
    if path is None or path.is_dir():
        return False
    parent = path.parent
    if parent.exists() and not parent.is_dir():
        return False
    try:
        parent.mkdir(parents=True, exist_ok=True)
        line = json.dumps(record, ensure_ascii=False, separators=(",", ":"))
        with open(path, "a", encoding="utf-8", newline="\n") as handle:
            handle.write(line + "\n")
            handle.flush()
            os.fsync(handle.fileno())
        return True
    except OSError as exc:
        logger.warning("Local feedback append failed: %s", exc)
        return False


def _gcs_feedback_exists_or_write(record: Dict[str, Any]) -> bool:
    if not FEEDBACK_GCS_BUCKET:
        return False
    client = _gcs_client()
    if client is None:
        return False
    blob = client.bucket(FEEDBACK_GCS_BUCKET).blob(_feedback_blob_name(str(record["id"])))
    line = json.dumps(record, ensure_ascii=False, separators=(",", ":"))
    try:
        # Atomic create across Cloud Run replicas. A retry can only acknowledge its own record.
        blob.upload_from_string(line, content_type="application/json", if_generation_match=0, timeout=3.0, retry=None)
    except Exception as exc:
        if getattr(exc, "code", None) != 412:
            raise
        prior = json.loads(blob.download_as_text(encoding="utf-8", timeout=3.0, retry=None))
        if prior.get("installId") != record.get("installId") or prior.get("id") != record.get("id"):
            raise FeedbackRejected(409, "feedback id conflict") from exc
    return True


def _write_feedback_unlocked(record: Dict[str, Any]) -> bool:
    if FEEDBACK_GCS_BUCKET:
        try:
            return _gcs_feedback_exists_or_write(record)
        except FeedbackRejected:
            raise
        except Exception as exc:
            raise FeedbackPersistError("feedback storage unavailable") from exc
    # Cloud Run local storage is transient and cannot acknowledge a durable write.
    if os.getenv("K_SERVICE"):
        return False
    return _append_local_feedback_unlocked(record)


def _persist_feedback(record: Dict[str, Any]) -> str:
    """Return a durable event id or fail closed."""
    event_id = str(record["id"])
    # GCS create-only writes are atomic across all workers. A process lock
    # around a remote call would serialize unrelated customers on one replica.
    if FEEDBACK_GCS_BUCKET:
        if not _write_feedback_unlocked(record):
            raise FeedbackPersistError("feedback storage unavailable")
        return event_id
    with FEEDBACK_LOCK:
        if not os.getenv("K_SERVICE"):
            existing = _read_local_feedback_unlocked(event_id)
            if existing is not None and existing.get("id"):
                if existing.get("installId") != record.get("installId"):
                    raise FeedbackRejected(409, "feedback id conflict")
                return str(existing["id"])
        if not _write_feedback_unlocked(record):
            raise FeedbackPersistError("feedback storage unavailable")
        return event_id


@api_router.post("/feedback", response_model=FeedbackResponse)
def post_feedback(request: FeedbackRequest, http_request: Request) -> FeedbackResponse:
    if FEEDBACK_REJECT_NON_OKHTTP:
        ua = http_request.headers.get("user-agent", "")
        if "okhttp" not in ua.lower():
            raise HTTPException(status_code=403, detail="Forbidden")
    try:
        record = _build_feedback_record(request, http_request)
        stored_id = _persist_feedback(record)
    except FeedbackRejected as exc:
        raise HTTPException(status_code=exc.status_code, detail=exc.detail) from exc
    except FeedbackPersistError:
        raise HTTPException(status_code=503, detail="feedback storage unavailable") from None
    _emit_structured_log(
        "feedback_stored",
        {
            "id": stored_id,
            "subject_key": build_subject_key(
                DIAGNOSTICS_HMAC_SECRET,
                install_id=record.get("installId"),
                client_ip=_client_ip(http_request),
            ),
            "app_version_code": record.get("appVersionCode"),
            "feedback_kind": record.get("feedbackKind"),
            "feedback_group": record.get("feedbackGroup"),
            "review_only": record.get("reviewOnly"),
            "learning_eligible": record.get("learningEligible"),
            "client_decision_policy_version": record.get("clientDecisionPolicyVersion"),
            "body_len": len(str(record.get("body") or "")),
            "body_hash": record.get("body_hash"),
        },
    )
    return FeedbackResponse(ok=True, id=stored_id)


# ---------------------------------------------------------------------------
# User-data deletion
#
# Endpoint:   DELETE /api/users/me
# Contract:   mirrors DeleteAccountClient.kt in the Android app.
#             Idempotent — returns 204 even when no rows exist for the id.
# ---------------------------------------------------------------------------

def _delete_local_feedback(install_id: str) -> int:
    """Rewrite the local JSONL dropping rows whose installId matches.

    Uses an atomic tmp-file + os.replace so a partial write never corrupts
    the live file. Holds FEEDBACK_LOCK for the full read-rewrite cycle.
    Returns the number of rows deleted.
    """
    if FEEDBACK_LOG_FILE is None or not FEEDBACK_LOG_FILE.exists():
        return 0
    deleted = 0
    tmp_path = FEEDBACK_LOG_FILE.with_suffix(".tmp")
    with FEEDBACK_LOCK:
        kept: list[str] = []
        with open(FEEDBACK_LOG_FILE, "r", encoding="utf-8") as fh:
            for raw in fh:
                raw = raw.rstrip("\n")
                if not raw:
                    continue
                try:
                    row = json.loads(raw)
                except json.JSONDecodeError:
                    kept.append(raw)
                    continue
                if row.get("installId") == install_id:
                    deleted += 1
                else:
                    kept.append(raw)
        with open(tmp_path, "w", encoding="utf-8") as fh:
            for line in kept:
                fh.write(line + "\n")
        os.replace(str(tmp_path), str(FEEDBACK_LOG_FILE))
    return deleted


def _delete_gcs_feedback(install_id: str) -> int:
    """Delete GCS feedback blobs whose JSON body contains a matching installId.

    Each blob is a single-row JSON object written by _persist_feedback.
    Downloads, checks, and deletes matching blobs one at a time.
    If GCS is not configured or any call fails, logs a warning and returns 0
    without raising.
    """
    client = _gcs_client()
    if client is None or not FEEDBACK_GCS_BUCKET:
        return 0
    deleted = 0
    try:
        bucket = client.bucket(FEEDBACK_GCS_BUCKET)
        blobs = list(bucket.list_blobs(prefix=FEEDBACK_GCS_PREFIX))
        for blob in blobs:
            try:
                content = blob.download_as_text(encoding="utf-8")
                row = json.loads(content)
                if row.get("installId") == install_id:
                    blob.delete()
                    deleted += 1
            except Exception as exc:  # noqa: BLE001
                logger.warning("GCS feedback deletion failed: %s", type(exc).__name__)
    except Exception as exc:  # noqa: BLE001
        logger.warning("GCS feedback deletion listing failed: %s", exc)
    return deleted


def _subject_hash(kind: str, value: Optional[str]) -> Optional[str]:
    if not value:
        return None
    raw = f"{kind}:{value}".encode("utf-8")
    return hashlib.sha256(raw).hexdigest()


def _entitlement_blob_names(install_id: str, firebase_uid: Optional[str]) -> List[str]:
    names: List[str] = []
    for kind, value in (("uid", firebase_uid), ("install", install_id)):
        digest = _subject_hash(kind, value)
        if digest:
            names.append(f"{ENTITLEMENT_GCS_PREFIX.rstrip('/')}/{kind}_{digest}.json")
    return names


def _local_entitlement_path(blob_name: str) -> Path:
    safe_name = blob_name.replace("/", "_")
    return FEEDBACK_LOG_DIR / safe_name


def _read_entitlement_blob(blob_name: str) -> Optional[Dict[str, Any]]:
    return _read_entitlement_version(blob_name)[0]


def _read_entitlement_version(blob_name: str) -> Tuple[Optional[Dict[str, Any]], Optional[int]]:
    client = _gcs_client()
    if os.getenv("K_SERVICE") and (client is None or not FEEDBACK_GCS_BUCKET):
        raise HTTPException(503, "Entitlement storage unavailable")
    if client is not None and FEEDBACK_GCS_BUCKET:
        try:
            bucket = client.bucket(FEEDBACK_GCS_BUCKET)
            blob = bucket.blob(blob_name)
            # A direct download avoids a second round trip for every entitlement.
            record = json.loads(blob.download_as_text(
                encoding="utf-8", timeout=_entitlement_io_timeout(), retry=None,
            ))
            return record, blob.generation
        except Exception as exc:  # noqa: BLE001
            from google.api_core.exceptions import NotFound

            if not isinstance(exc, NotFound):
                logger.warning("GCS entitlement read failed: %s", type(exc).__name__)
                if os.getenv("K_SERVICE"):
                    raise HTTPException(503, "Entitlement storage unavailable") from None
            if os.getenv("K_SERVICE"):
                return None, None
    path = _local_entitlement_path(blob_name)
    if path.exists():
        try:
            return json.loads(path.read_text(encoding="utf-8")), None
        except Exception as exc:  # noqa: BLE001
            logger.warning("Local entitlement read failed for %s: %s", path, exc)
    return None, None


def _trial_duration_ms_from_record(row: Dict[str, Any], started: int) -> int:
    duration_ms = row.get("trialDurationMs")
    if isinstance(duration_ms, int) and duration_ms > 0:
        return duration_ms
    duration_days = row.get("trialDurationDays")
    if isinstance(duration_days, int) and duration_days > 0:
        return duration_days * 24 * 60 * 60 * 1000
    expires = row.get("trialExpiresAt")
    if isinstance(expires, int) and expires > started:
        return expires - started
    return TRIAL_MS


def _trial_duration_days(duration_ms: int) -> int:
    day_ms = 24 * 60 * 60 * 1000
    return max(1, (duration_ms + day_ms - 1) // day_ms)


def _load_entitlement(install_id: str, firebase_uid: Optional[str]) -> Dict[str, Any]:
    records = [_read_entitlement_blob(name) for name in _entitlement_blob_names(install_id, firebase_uid)]
    return _merge_entitlements(install_id, firebase_uid, [row for row in records if row])


def _merge_entitlements(
    install_id: str, firebase_uid: Optional[str], records: List[Dict[str, Any]],
) -> Dict[str, Any]:
    now = int(time.time() * 1000)
    merged: Dict[str, Any] = {
        "installId": install_id,
        "firebaseUid": firebase_uid,
        "trialStartedAt": None,
        "trialExpiresAt": None,
        "trialPolicyVersion": TRIAL_POLICY_VERSION,
        "trialDurationDays": DEFAULT_TRIAL_DAYS,
        "trialDurationMs": TRIAL_MS,
        "proActive": False,
        "purchasePolicyVersion": PURCHASE_POLICY_VERSION,
        "updatedAt": now,
    }
    for row in records:
        started = row.get("trialStartedAt")
        if isinstance(started, int):
            duration_ms = _trial_duration_ms_from_record(row, started)
            row_expires = row.get("trialExpiresAt")
            if not isinstance(row_expires, int):
                row_expires = started + duration_ms
            current_started = merged.get("trialStartedAt")
            merged["trialStartedAt"] = (
                min(current_started, started) if isinstance(current_started, int) else started
            )
            current_expires = merged.get("trialExpiresAt")
            if not isinstance(current_expires, int) or row_expires > current_expires:
                merged["trialExpiresAt"] = row_expires
                merged["trialDurationMs"] = duration_ms
                merged["trialDurationDays"] = int(row.get("trialDurationDays") or _trial_duration_days(duration_ms))
                merged["trialPolicyVersion"] = row.get("trialPolicyVersion") or TRIAL_POLICY_VERSION
        gift_expiry = row.get("giftExpiresAt")
        if isinstance(gift_expiry, int) and gift_expiry > merged.get("giftExpiresAt", 0):
            for key in ("giftExpiresAt", "giftGrantedAt", "giftDurationDays", "grantSource", "grantReason"):
                if key in row:
                    merged[key] = row[key]
        row_expires = row.get("proExpiresAt")
        row_active = bool(row.get("proActive")) and (
            not isinstance(row_expires, int) or now < row_expires
        )
        # Never pair one alias's token with the other alias's later or lifetime grant.
        current_expires = merged.get("proExpiresAt")
        if merged["proActive"] and (
            not row_active or current_expires is None
            or (isinstance(row_expires, int) and row_expires <= current_expires)
        ):
            continue
        merged["proActive"] = row_active
        for key in ("proExpiresAt", "purchaseProductId", "purchaseProductType",
                    "purchaseTokenHash", "lastValidationStatus", "purchasePolicyVersion"):
            if key in row:
                merged[key] = row[key]
            else:
                merged.pop(key, None)
    return merged


def _write_entitlement(
    record: Dict[str, Any], *, only_blob: Optional[str] = None, generation: Optional[int] = None,
) -> None:
    line = json.dumps(record, ensure_ascii=False)
    blob_names = [only_blob] if only_blob else _entitlement_blob_names(
        str(record.get("installId") or ""),
        record.get("firebaseUid"),
    )
    client = _gcs_client()
    for blob_name in blob_names:
        wrote_gcs = False
        if client is not None and FEEDBACK_GCS_BUCKET:
            # An old revocation must not overwrite a new purchase or gift that
            # arrived after we inspected this alias, even on another instance.
            if only_blob and generation is None:
                raise HTTPException(503, "Entitlement version unavailable")
            try:
                client.bucket(FEEDBACK_GCS_BUCKET).blob(blob_name).upload_from_string(
                    line,
                    content_type="application/json",
                    if_generation_match=generation,
                    timeout=_entitlement_io_timeout(),
                    retry=None,
                )
                wrote_gcs = True
            except Exception as exc:  # noqa: BLE001
                logger.warning("GCS entitlement write failed: %s", type(exc).__name__)
                if only_blob:
                    raise HTTPException(503, "Entitlement update failed") from None
        if not wrote_gcs:
            if os.getenv("K_SERVICE"):
                raise HTTPException(503, "Entitlement storage unavailable")
            # Only local file writes need this process lock. Holding it during
            # network I/O stalls unrelated users when storage is slow.
            with ENTITLEMENT_LOCK:
                path = _local_entitlement_path(blob_name)
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(line, encoding="utf-8")


def _entitlement_response(record: Dict[str, Any], status: str = "ok") -> Dict[str, Any]:
    now = int(time.time() * 1000)
    trial_started = record.get("trialStartedAt")
    trial_expires = record.get("trialExpiresAt")
    pro_expires = record.get("proExpiresAt")
    trial_active = isinstance(trial_expires, int) and now < trial_expires
    pro_active = bool(record.get("proActive")) and (
        not isinstance(pro_expires, int) or now < pro_expires
    )
    return {
        "ok": True,
        "status": status,
        "trialStartedAt": trial_started,
        "trialExpiresAt": trial_expires,
        "trialActive": trial_active,
        "trialUsed": isinstance(trial_started, int),
        "trialPolicyVersion": record.get("trialPolicyVersion") or TRIAL_POLICY_VERSION,
        "trialDurationDays": int(record.get("trialDurationDays") or DEFAULT_TRIAL_DAYS),
        "proActive": pro_active,
        "proExpiresAt": pro_expires,
        "purchasePolicyVersion": record.get("purchasePolicyVersion") or PURCHASE_POLICY_VERSION,
    }


def _delete_entitlements(install_id: str, firebase_uid: Optional[str]) -> int:
    deleted = 0
    client = _gcs_client()
    for blob_name in _entitlement_blob_names(install_id, firebase_uid):
        if client is not None and FEEDBACK_GCS_BUCKET:
            try:
                blob = client.bucket(FEEDBACK_GCS_BUCKET).blob(blob_name)
                if blob.exists():
                    blob.delete()
                    deleted += 1
            except Exception as exc:  # noqa: BLE001
                logger.warning("GCS entitlement delete failed for %s: %s", blob_name, exc)
        path = _local_entitlement_path(blob_name)
        if path.exists():
            path.unlink()
            deleted += 1
    return deleted


def _bearer_value(authorization: Optional[str]) -> str:
    raw = (authorization or "").strip()
    if raw.lower().startswith("bearer "):
        return raw[7:].strip()
    return raw


def _require_admin(
    authorization: Optional[str],
    x_admin_token: Optional[str],
) -> None:
    if not ADMIN_API_TOKEN:
        raise HTTPException(status_code=503, detail="admin API disabled")
    provided = (x_admin_token or "").strip() or _bearer_value(authorization)
    if not provided or not hmac.compare_digest(provided, ADMIN_API_TOKEN):
        raise HTTPException(status_code=401, detail="invalid admin token")


def _require_admin_subject(install_id: Optional[str], firebase_uid: Optional[str]) -> None:
    if not (install_id or firebase_uid):
        raise HTTPException(status_code=400, detail="installId or firebaseUid is required")


def _record_pro_active(record: Dict[str, Any], now: Optional[int] = None) -> bool:
    now = now if now is not None else int(time.time() * 1000)
    pro_expires = record.get("proExpiresAt")
    return bool(record.get("proActive")) and (
        not isinstance(pro_expires, int) or now < pro_expires
    )


def _record_trial_active(record: Dict[str, Any], now: Optional[int] = None) -> bool:
    now = now if now is not None else int(time.time() * 1000)
    trial_expires = record.get("trialExpiresAt")
    return isinstance(trial_expires, int) and now < trial_expires


def _admin_public_entitlement(record: Dict[str, Any]) -> Dict[str, Any]:
    response = _entitlement_response(record)
    for key in (
        "installId",
        "firebaseUid",
        "purchaseProductId",
        "purchaseProductType",
        "lastValidationStatus",
        "grantSource",
        "grantReason",
        "giftGrantedAt",
        "giftDurationDays",
        "giftExpiresAt",
        "updatedAt",
    ):
        if record.get(key) is not None:
            response[key] = record[key]
    response["hasPurchaseToken"] = bool(record.get("purchaseTokenHash"))
    return response


def _iter_local_entitlement_records() -> List[Dict[str, Any]]:
    safe_prefix = ENTITLEMENT_GCS_PREFIX.rstrip("/").replace("/", "_")
    records: List[Dict[str, Any]] = []
    try:
        for path in FEEDBACK_LOG_DIR.glob(f"{safe_prefix}_*.json"):
            try:
                records.append(json.loads(path.read_text(encoding="utf-8")))
            except Exception as exc:  # noqa: BLE001
                logger.warning("Local entitlement stats read failed for %s: %s", path, exc)
    except Exception as exc:  # noqa: BLE001
        logger.warning("Local entitlement stats listing failed: %s", exc)
    return records


def _iter_gcs_entitlement_records() -> List[Dict[str, Any]]:
    client = _gcs_client()
    if client is None or not FEEDBACK_GCS_BUCKET:
        return []
    records: List[Dict[str, Any]] = []
    prefix = ENTITLEMENT_GCS_PREFIX.rstrip("/") + "/"
    try:
        bucket = client.bucket(FEEDBACK_GCS_BUCKET)
        for blob in bucket.list_blobs(prefix=prefix):
            if not blob.name.endswith(".json"):
                continue
            try:
                records.append(json.loads(blob.download_as_text(encoding="utf-8")))
            except Exception as exc:  # noqa: BLE001
                logger.warning("GCS entitlement stats read failed for %s: %s", blob.name, exc)
    except Exception as exc:  # noqa: BLE001
        logger.warning("GCS entitlement stats listing failed: %s", exc)
    return records


def _entitlement_subject_key(record: Dict[str, Any]) -> str:
    firebase_uid = str(record.get("firebaseUid") or "").strip()
    install_id = str(record.get("installId") or "").strip()
    if firebase_uid:
        return f"uid:{firebase_uid}"
    if install_id:
        return f"install:{install_id}"
    stable = json.dumps(record, sort_keys=True, ensure_ascii=False)
    return "record:" + hashlib.sha256(stable.encode("utf-8")).hexdigest()


def _entitlement_subject_hash(record: Dict[str, Any]) -> str:
    return hashlib.sha256(_entitlement_subject_key(record).encode("utf-8")).hexdigest()[:16]


def _all_entitlement_records() -> List[Dict[str, Any]]:
    unique: Dict[str, Dict[str, Any]] = {}
    for record in [*_iter_gcs_entitlement_records(), *_iter_local_entitlement_records()]:
        if not isinstance(record, dict):
            continue
        key = _entitlement_subject_key(record)
        current = unique.get(key)
        if current is None or int(record.get("updatedAt") or 0) >= int(current.get("updatedAt") or 0):
            unique[key] = record
    return list(unique.values())


class EntitlementRequest(BaseModel):
    installId: str = Field(..., min_length=8, max_length=128)
    firebaseUid: Optional[str] = Field(None, max_length=128)


class EntitlementResponse(BaseModel):
    ok: bool
    status: str = "ok"
    trialStartedAt: Optional[int] = None
    trialExpiresAt: Optional[int] = None
    trialActive: bool = False
    trialUsed: bool = False
    trialPolicyVersion: str = TRIAL_POLICY_VERSION
    trialDurationDays: int = DEFAULT_TRIAL_DAYS
    proActive: bool = False
    proExpiresAt: Optional[int] = None
    purchasePolicyVersion: str = PURCHASE_POLICY_VERSION


class PurchaseVerifyRequest(EntitlementRequest):
    packageName: str = PLAY_PACKAGE_NAME
    productId: str
    purchaseToken: str = Field(..., min_length=8)
    productType: Optional[str] = None


class PurchaseVerifyResponse(EntitlementResponse):
    validationStatus: str


class AdminGrantProRequest(BaseModel):
    installId: Optional[str] = Field(None, min_length=8, max_length=128)
    firebaseUid: Optional[str] = Field(None, min_length=4, max_length=128)
    durationDays: int = Field(365, ge=1, le=3650)
    reason: str = Field("gift", min_length=1, max_length=80)
    note: Optional[str] = Field(None, max_length=240)


@api_router.get("/entitlements/me", response_model=EntitlementResponse)
def get_entitlement(installId: str, firebaseUid: Optional[str] = None) -> Dict[str, Any]:
    return _entitlement_response(_load_entitlement(installId, firebaseUid))


@api_router.post("/trial/start", response_model=EntitlementResponse)
def start_trial(request: EntitlementRequest) -> Dict[str, Any]:
    record = _load_entitlement(request.installId, request.firebaseUid)
    now = int(time.time() * 1000)
    if not isinstance(record.get("trialStartedAt"), int):
        record["trialStartedAt"] = now
        record["trialExpiresAt"] = now + TRIAL_MS
        record["trialPolicyVersion"] = TRIAL_POLICY_VERSION
        record["trialDurationDays"] = DEFAULT_TRIAL_DAYS
        record["trialDurationMs"] = TRIAL_MS
        record["updatedAt"] = now
        _write_entitlement(record)
        logger.info("trial started", extra={"installId": request.installId, "has_uid": bool(request.firebaseUid)})
    return _entitlement_response(record)


@api_router.get("/admin/entitlements/lookup")
def admin_lookup_entitlement(
    installId: Optional[str] = None,
    firebaseUid: Optional[str] = None,
    authorization: Optional[str] = Header(default=None),
    x_admin_token: Optional[str] = Header(default=None),
) -> Dict[str, Any]:
    _require_admin(authorization, x_admin_token)
    _require_admin_subject(installId, firebaseUid)
    record = _load_entitlement(installId or "", firebaseUid)
    return {"ok": True, "entitlement": _admin_public_entitlement(record)}


@api_router.post("/admin/entitlements/grant-pro")
def admin_grant_pro(
    request: AdminGrantProRequest,
    authorization: Optional[str] = Header(default=None),
    x_admin_token: Optional[str] = Header(default=None),
) -> Dict[str, Any]:
    _require_admin(authorization, x_admin_token)
    _require_admin_subject(request.installId, request.firebaseUid)
    record = _load_entitlement(request.installId or "", request.firebaseUid)
    now = int(time.time() * 1000)
    gift_expires_at = now + request.durationDays * 24 * 60 * 60 * 1000
    existing_expires = record.get("proExpiresAt")
    existing_indefinite_pro = bool(record.get("proActive")) and not isinstance(existing_expires, int)

    record["installId"] = request.installId or record.get("installId") or ""
    record["firebaseUid"] = request.firebaseUid or record.get("firebaseUid")
    record["proActive"] = True
    if not existing_indefinite_pro:
        record["proExpiresAt"] = max(existing_expires, gift_expires_at) if isinstance(existing_expires, int) else gift_expires_at
    record["purchasePolicyVersion"] = PURCHASE_POLICY_VERSION
    record["grantSource"] = "gift"
    record["grantReason"] = request.reason.strip()
    record["giftGrantedAt"] = now
    record["giftDurationDays"] = request.durationDays
    record["giftExpiresAt"] = gift_expires_at
    record["lastValidationStatus"] = "gift"
    record["updatedAt"] = now
    if request.note:
        record["grantNote"] = request.note.strip()
    _write_entitlement(record)
    logger.info(
        "admin gift pro granted",
        extra={
            "has_install": bool(request.installId),
            "has_uid": bool(request.firebaseUid),
            "duration_days": request.durationDays,
            "reason": record["grantReason"],
        },
    )
    return {"ok": True, "entitlement": _admin_public_entitlement(record)}


@api_router.get("/admin/entitlements/stats")
def admin_entitlement_stats(
    authorization: Optional[str] = Header(default=None),
    x_admin_token: Optional[str] = Header(default=None),
) -> Dict[str, Any]:
    _require_admin(authorization, x_admin_token)
    now = int(time.time() * 1000)
    records = _all_entitlement_records()
    active_pro = [row for row in records if _record_pro_active(row, now)]
    active_gift = [row for row in active_pro if row.get("grantSource") == "gift"]
    active_paid = [row for row in active_pro if row.get("purchaseTokenHash")]
    active_trial = [row for row in records if _record_trial_active(row, now)]
    trial_used = [row for row in records if isinstance(row.get("trialStartedAt"), int)]
    expired_pro = [
        row
        for row in records
        if bool(row.get("proActive")) and isinstance(row.get("proExpiresAt"), int) and now >= row["proExpiresAt"]
    ]
    recent_gifts = sorted(
        [row for row in records if row.get("grantSource") == "gift"],
        key=lambda row: int(row.get("giftGrantedAt") or row.get("updatedAt") or 0),
        reverse=True,
    )[:10]
    return {
        "ok": True,
        "generatedAt": now,
        "storage": {
            "gcsBucketConfigured": bool(FEEDBACK_GCS_BUCKET),
            "entitlementPrefix": ENTITLEMENT_GCS_PREFIX,
        },
        "counts": {
            "knownEntitlementSubjects": len(records),
            "activePro": len(active_pro),
            "activeGiftPro": len(active_gift),
            "activePaidProKnownToBackend": len(active_paid),
            "activeTrial": len(active_trial),
            "trialUsed": len(trial_used),
            "expiredPro": len(expired_pro),
        },
        "recentGiftGrants": [
            {
                "subjectHash": _entitlement_subject_hash(row),
                "active": _record_pro_active(row, now),
                "grantReason": row.get("grantReason"),
                "giftGrantedAt": row.get("giftGrantedAt"),
                "proExpiresAt": row.get("proExpiresAt"),
                "giftDurationDays": row.get("giftDurationDays"),
            }
            for row in recent_gifts
        ],
        "notes": [
            "Paid counts include only purchases that have reached this backend purchase verification endpoint.",
            "Per-user classification usage is not available here because /api/classify does not currently receive installId or firebaseUid.",
        ],
    }


def _parse_play_timestamp_ms(value: Optional[str]) -> Optional[int]:
    if not value:
        return None
    try:
        parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
        if parsed.tzinfo is None:
            parsed = parsed.replace(tzinfo=timezone.utc)
        return int(parsed.timestamp() * 1000)
    except ValueError:
        logger.warning("Could not parse Play timestamp: %s", value)
        return None


def _play_validation_error(exc: Exception) -> PlayValidationResult:
    try:
        from googleapiclient.errors import HttpError  # type: ignore
    except Exception:  # noqa: BLE001
        HttpError = ()  # type: ignore
    if HttpError and isinstance(exc, HttpError):
        status = getattr(getattr(exc, "resp", None), "status", None)
        if status in {400, 404}:
            logger.info("Play purchase token invalid: status=%s", status)
            return PlayValidationResult(status="invalid", valid=False)
        if status in {401, 403}:
            logger.warning("Play purchase validation permission/config failure: status=%s", status)
            return PlayValidationResult(status="unavailable", valid=None)
        if isinstance(status, int) and status >= 500:
            logger.warning("Play purchase validation service failure: status=%s", status)
            return PlayValidationResult(status="unavailable", valid=None)
    # HttpError text can include a request URL containing the purchase token.
    logger.warning("Play purchase validation unavailable: %s", type(exc).__name__)
    return PlayValidationResult(status="unavailable", valid=None)


def _validate_subscription_purchase(req: PurchaseVerifyRequest) -> PlayValidationResult:
    try:
        result = _android_publisher_service().purchases().subscriptionsv2().get(
            packageName=req.packageName or PLAY_PACKAGE_NAME,
            token=req.purchaseToken,
        ).execute(num_retries=0)
        matching_items = [
            item
            for item in result.get("lineItems", [])
            if item.get("productId") == req.productId
        ]
        if not matching_items:
            logger.info("Play subscription token does not include productId=%s", req.productId)
            return PlayValidationResult(status="invalid", valid=False, product_type="subs")
        state = result.get("subscriptionState")
        if state in {
            "SUBSCRIPTION_STATE_EXPIRED", "SUBSCRIPTION_STATE_ON_HOLD",
            "SUBSCRIPTION_STATE_PAUSED", "SUBSCRIPTION_STATE_PENDING_PURCHASE_CANCELED",
        }:
            # A successful lookup can report loss of access before the old paid end.
            return PlayValidationResult(status="verified", valid=False, product_type="subs")
        if state not in {
            "SUBSCRIPTION_STATE_ACTIVE", "SUBSCRIPTION_STATE_IN_GRACE_PERIOD",
            "SUBSCRIPTION_STATE_CANCELED",  # Renewal stopped, paid time remains.
        }:
            return PlayValidationResult(status="invalid", valid=False, product_type="subs")
        expires_at = max(
            (
                parsed
                for item in matching_items
                for parsed in [_parse_play_timestamp_ms(item.get("expiryTime"))]
                if isinstance(parsed, int)
            ),
            default=None,
        )
        if expires_at is None:
            logger.info("Play subscription token has no expiryTime for productId=%s", req.productId)
            return PlayValidationResult(status="invalid", valid=False, product_type="subs")
        now = int(time.time() * 1000)
        return PlayValidationResult(
            status="verified",
            valid=expires_at > now,
            product_type="subs",
            expires_at_ms=expires_at,
        )
    except Exception as exc:  # noqa: BLE001
        result = _play_validation_error(exc)
        result.product_type = "subs"
        return result


def _validate_one_time_purchase(req: PurchaseVerifyRequest) -> PlayValidationResult:
    try:
        result = _android_publisher_service().purchases().products().get(
            packageName=req.packageName or PLAY_PACKAGE_NAME,
            productId=req.productId,
            token=req.purchaseToken,
        ).execute(num_retries=0)
        state = result.get("purchaseState")
        return PlayValidationResult(status="verified", valid=type(state) is int and state == 0, product_type="inapp")
    except Exception as exc:  # noqa: BLE001
        result = _play_validation_error(exc)
        result.product_type = "inapp"
        return result


def _validate_play_purchase(req: PurchaseVerifyRequest) -> PlayValidationResult:
    if (req.packageName and req.packageName != PLAY_PACKAGE_NAME) or req.productId not in {
        PRO_YEARLY_PRODUCT_ID, PRO_LIFETIME_PRODUCT_ID,
    }:
        return PlayValidationResult(status="invalid", valid=False)
    if req.productId == PRO_YEARLY_PRODUCT_ID:
        return _validate_subscription_purchase(req)
    return _validate_one_time_purchase(req)


@api_router.post("/purchases/verify", response_model=PurchaseVerifyResponse)
def verify_purchase(request: PurchaseVerifyRequest) -> Dict[str, Any]:
    started = time.monotonic()
    deadline_token = _PURCHASE_DEADLINE.set(started + 8.0)
    status = "error"
    model_state = _MODELS is not None
    try:
        response = _verify_purchase(request)
        status = response["validationStatus"]
        return response
    finally:
        _PURCHASE_DEADLINE.reset(deadline_token)
        _emit_structured_log("purchase_verification", {
            "validation_status": status,
            "models_loaded_at_start": model_state,
            "elapsed_ms": round((time.monotonic() - started) * 1000),
        }, severity="WARNING" if status in {"error", "unavailable"} else "INFO")


def _end_matching_subscription(request: PurchaseVerifyRequest, token_hash: str) -> Dict[str, Any]:
    # An install and a signed-in user may have different purchases. Only update
    # aliases that actually contain this subscription, never a merged snapshot.
    now = int(time.time() * 1000)
    records = []
    for name in _entitlement_blob_names(request.installId, request.firebaseUid):
        row, generation = _read_entitlement_version(name)
        if not row:
            continue
        records.append(row)
        if (row.get("purchaseProductId") != PRO_YEARLY_PRODUCT_ID
                or row.get("purchaseTokenHash") != token_hash):
            continue
        gift_end = row.get("giftExpiresAt")
        has_gift = isinstance(gift_end, int) and gift_end > now
        row.update(proActive=has_gift, proExpiresAt=gift_end if has_gift else None,
                   lastValidationStatus="invalid", updatedAt=now)
        for key in ("purchaseProductId", "purchaseProductType", "purchaseTokenHash"):
            row.pop(key, None)
        _write_entitlement(row, only_blob=name, generation=generation)
    return _merge_entitlements(request.installId, request.firebaseUid, records)


def _verify_purchase(request: PurchaseVerifyRequest) -> Dict[str, Any]:
    validation = _validate_play_purchase(request)
    token_hash = hashlib.sha256(request.purchaseToken.encode("utf-8")).hexdigest()
    # Only a successful, product-matched Play lookup can terminate paid time.
    # A bad request, missing item, malformed expiry or outage is not revocation.
    if validation.product_type == "subs" and validation.status == "verified" and validation.valid is False:
        record = _end_matching_subscription(request, token_hash)
        response = _entitlement_response(record, status="subscription_inactive")
        response["validationStatus"] = "invalid"
        return response
    record = _load_entitlement(request.installId, request.firebaseUid)
    if validation.valid is False:
        response = _entitlement_response(record)
        response["validationStatus"] = "invalid"
        return response
    if validation.valid is True:
        if validation.product_type == "subs" and record["proActive"] and record.get("proExpiresAt") is None:
            # Restoring an annual plan must never replace a lifetime purchase.
            return {**_entitlement_response(record), "validationStatus": validation.status}
        now = int(time.time() * 1000)
        record["proActive"] = True
        record["purchaseProductId"] = request.productId
        record["purchaseProductType"] = validation.product_type
        record["purchasePolicyVersion"] = PURCHASE_POLICY_VERSION
        record["purchaseTokenHash"] = token_hash
        record["lastValidationStatus"] = validation.status
        if validation.expires_at_ms is not None:
            record["proExpiresAt"] = max(validation.expires_at_ms, record.get("giftExpiresAt", 0))
        else:
            record.pop("proExpiresAt", None)
        record["updatedAt"] = now
        _write_entitlement(record)
    response = _entitlement_response(record)
    response["validationStatus"] = validation.status
    return response


@api_router.delete("/users/me", status_code=204, response_model=None)
def delete_user_me(
    installId: str,
    uid: Optional[str] = None,
    authorization: Optional[str] = Header(default=None),
) -> None:
    if not installId:
        raise HTTPException(status_code=400, detail="installId is required")
    raw_token = (authorization or "").strip()
    if raw_token.startswith("Bearer "):
        raw_token = raw_token[len("Bearer "):]
    if not raw_token or raw_token != installId:
        raise HTTPException(status_code=401, detail="bearer mismatch")

    local_count = _delete_local_feedback(installId)
    gcs_count = _delete_gcs_feedback(installId)
    entitlement_count = _delete_entitlements(installId, uid)

    _emit_structured_log(
        "user_data_deleted",
        {
            "subject_key": build_subject_key(
                DIAGNOSTICS_HMAC_SECRET,
                install_id=installId,
                firebase_uid=uid,
            ),
            "rows_local": local_count,
            "rows_gcs": gcs_count,
            "entitlements": entitlement_count,
        },
    )


def extract_heuristic_features(text: str, sender: Optional[str]) -> Any:
    import numpy as np

    text = text or ""
    sender = sender or ""
    features = [1.0 if pattern.search(text) else 0.0 for pattern in TEXT_PATTERNS]
    sender_upper = sender.upper()
    features.extend(1.0 if pattern.search(sender_upper) else 0.0 for pattern in SENDER_PATTERNS)
    return np.asarray(features, dtype=np.float32)


def build_feature_matrix(text: str, sender: Optional[str]) -> Any:
    from scipy.sparse import csr_matrix, hstack

    tfidf = _models()[0].transform([text])
    heuristics = extract_heuristic_features(text, sender).reshape(1, -1)
    heuristics_sparse = csr_matrix(heuristics)
    return hstack([tfidf, heuristics_sparse], format="csr")


def normalize_bool(value: Any) -> bool:
    if isinstance(value, bool):
        return value
    if value is None:
        return False
    if isinstance(value, (int, float)):
        return value != 0
    if isinstance(value, str):
        return value.strip().lower() in {"true", "yes", "1"}
    return False


def normalize_intent(intent: Optional[str], is_otp: bool) -> str:
    if not is_otp:
        return "NOT_OTP"
    if not intent:
        return "NOT_OTP"
    candidate = intent.strip().upper().replace(" ", "_")
    candidate = INTENT_ALIASES.get(candidate, candidate)
    return candidate if candidate in INTENT_LABELS else "NOT_OTP"


def heuristic_confident_veto(heuristic_result: Dict[str, Any]) -> bool:
    """Return True when heuristics explicitly block OTP classification."""
    if heuristic_result.get("isOtp"):
        return False
    if float(heuristic_result.get("confidence", 0.0) or 0.0) > 0.0:
        return False
    reasons = heuristic_result.get("reasons") or []
    return any(
        str(reason).lower().startswith("heuristic otp veto:")
        for reason in reasons
    )


def _should_suppress_otp_for_phishing(danger_signals: List[str]) -> bool:
    return any(
        signal.startswith("KYC / account-blocked urgency")
        or signal.startswith("brand-domain mismatch")
        for signal in danger_signals
    )


def build_messages(sender: Optional[str], sms_text: str) -> List[Dict[str, str]]:
    sender_str = sender.strip() if sender else "UNKNOWN"
    sms_str = sms_text.replace("\r\n", "\n").strip()
    user_content = USER_TEMPLATE.format(sender=sender_str, sms=sms_str)
    return [
        {"role": "system", "content": SYSTEM_PROMPT},
        {"role": "user", "content": user_content},
    ]


def call_groq(messages: List[Dict[str, str]]) -> Dict[str, Any]:
    kwargs: Dict[str, Any] = {
        "temperature": 0.0,
        "max_tokens": GROQ_MAX_TOKENS,
    }
    if GROQ_REASONING_EFFORT is not None:
        kwargs["reasoning_effort"] = GROQ_REASONING_EFFORT
    return GROQ_TRANSPORT.post_chat_completions(
        messages,
        **kwargs,
    )


def extract_prediction(raw: Dict[str, Any]) -> Optional[Dict[str, Any]]:
    try:
        content = raw["choices"][0]["message"]["content"]
    except (KeyError, IndexError):
        return None
    try:
        return json.loads(content)
    except json.JSONDecodeError:
        return None


def _groq_token_usage(raw: Dict[str, Any]) -> tuple[int, int]:
    usage = raw.get("usage") if isinstance(raw, dict) else None
    if not isinstance(usage, dict):
        return 0, 0
    try:
        prompt_tokens = int(usage.get("prompt_tokens") or 0)
    except (TypeError, ValueError):
        prompt_tokens = 0
    try:
        completion_tokens = int(usage.get("completion_tokens") or 0)
    except (TypeError, ValueError):
        completion_tokens = 0
    return max(0, prompt_tokens), max(0, completion_tokens)


def call_groq_full_classification(text: str, sender: Optional[str]) -> GroqSmsFullResult:
    messages = build_messages(sender or "UNKNOWN", text)
    start = time.time()
    raw_response = call_groq(messages)
    parsed = extract_prediction(raw_response)
    latency_ms = (time.time() - start) * 1000
    if not parsed:
        raise ValueError("Groq response missing valid JSON content.")
    is_otp_flag = normalize_bool(parsed.get("is_otp", True))
    intent = normalize_intent(parsed.get("otp_intent"), is_otp_flag)
    is_phishing = normalize_bool(parsed.get("is_phishing", False))
    prompt_tokens, completion_tokens = _groq_token_usage(raw_response)
    return GroqSmsFullResult(
        intent=intent,
        is_phishing=is_phishing,
        latency_ms=latency_ms,
        raw_response=raw_response,
        prompt_tokens=prompt_tokens,
        completion_tokens=completion_tokens,
    )


def call_groq_phishing_light(text: str, sender: Optional[str]) -> GroqSmsFullResult:
    """Smaller prompt when only a phishing verdict is needed (no intent labels)."""
    sender_str = (sender or "UNKNOWN").strip()
    sms_str = (text or "").replace("\r\n", "\n").strip()
    system = (
        "You classify SMS for phishing/scam (credential theft, fake bank links, "
        "malicious shortened URLs, impersonation). Legitimate bank marketing or "
        "security education from known banks is NOT phishing.\n"
        'Reply ONLY with JSON: {"is_phishing": <true|false>}. No other keys.'
    )
    user = f"Sender: {sender_str}\nSMS: {sms_str}\nReturn JSON now."
    messages = [{"role": "system", "content": system}, {"role": "user", "content": user}]
    start = time.time()
    raw_response = call_groq(messages)
    parsed = extract_prediction(raw_response) or {}
    latency_ms = (time.time() - start) * 1000
    is_phishing = normalize_bool(parsed.get("is_phishing", False))
    prompt_tokens, completion_tokens = _groq_token_usage(raw_response)
    return GroqSmsFullResult(
        intent="NOT_OTP",
        is_phishing=is_phishing,
        latency_ms=latency_ms,
        raw_response=raw_response,
        prompt_tokens=prompt_tokens,
        completion_tokens=completion_tokens,
    )


def _client_ip(request: Optional[Request]) -> str:
    if request is None:
        return "direct"
    forwarded = request.headers.get("x-forwarded-for", "").split(",")[0].strip()
    if forwarded:
        return forwarded
    client = request.client
    return client.host if client else "unknown"


def _hashed_subject(value: str) -> str:
    return hashlib.sha256(value.encode("utf-8")).hexdigest()[:16]


def _hash_matches(value: str, hashes: Set[str]) -> bool:
    digest = hashlib.sha256(value.encode("utf-8")).hexdigest()
    return any(digest == item or (len(item) >= 16 and digest.startswith(item)) for item in hashes)


def _value_blocked(value: Optional[str], raw_values: Set[str], hashes: Set[str]) -> bool:
    if not value:
        return False
    cleaned = value.strip()
    return cleaned in raw_values or _hash_matches(cleaned, hashes)


def _install_or_user_disabled(install_id: Optional[str], firebase_uid: Optional[str]) -> bool:
    return _value_blocked(
        install_id,
        APP_CONFIG_BLOCKED_INSTALL_IDS,
        APP_CONFIG_BLOCKED_INSTALL_ID_HASHES,
    ) or _value_blocked(
        firebase_uid,
        APP_CONFIG_BLOCKED_FIREBASE_UIDS,
        APP_CONFIG_BLOCKED_FIREBASE_UID_HASHES,
    )


def _rate_window_allowed(
    key: str,
    now: float,
    per_minute: int,
    per_day: int,
) -> tuple[bool, str]:
    day_cutoff = now - 86_400
    minute_cutoff = now - 60
    with RATE_LIMIT_LOCK:
        bucket = CLASSIFY_RATE_BUCKETS[key]
        while bucket and bucket[0] < day_cutoff:
            bucket.popleft()
        day_count = len(bucket)
        minute_count = sum(1 for ts in bucket if ts >= minute_cutoff)
        if minute_count >= per_minute:
            return False, "minute"
        if day_count >= per_day:
            return False, "day"
        bucket.append(now)
    return True, "ok"


def _enforce_classify_rate_limit(req: ClassifyRequest, http_request: Optional[Request]) -> None:
    if not CLASSIFY_RATE_LIMIT_ENABLED:
        return
    if http_request is None:
        return
    subject = (req.firebaseUid or req.installId or "").strip()
    if subject:
        key = f"install:{subject}"
        per_minute = CLASSIFY_INSTALL_LIMIT_PER_MINUTE
        per_day = CLASSIFY_INSTALL_LIMIT_PER_DAY
        subject_kind = "install"
    else:
        ip = _client_ip(http_request)
        key = f"ip:{ip}"
        per_minute = CLASSIFY_IP_LIMIT_PER_MINUTE
        per_day = CLASSIFY_IP_LIMIT_PER_DAY
        subject_kind = "ip"
    allowed, window = _rate_window_allowed(key, time.time(), per_minute, per_day)
    if allowed:
        return
    logger.warning(
        "classify rate limit exceeded",
        extra={
            "subject_kind": subject_kind,
            "subject_hash": _hashed_subject(key),
            "window": window,
            "app_version_code": req.appVersionCode,
        },
    )
    if CLASSIFY_RATE_LIMIT_LOG_ONLY:
        return
    raise HTTPException(
        status_code=429,
        detail="Too many classify requests. Please try again shortly.",
        headers={"Retry-After": "60" if window == "minute" else "3600"},
    )


def _enforce_not_blocked(req: ClassifyRequest) -> None:
    if not _install_or_user_disabled(req.installId, req.firebaseUid):
        return
    logger.warning(
        "blocked install attempted classify",
        extra={
            "install_hash": _hashed_subject(req.installId or "") if req.installId else None,
            "firebase_uid_hash": _hashed_subject(req.firebaseUid or "") if req.firebaseUid else None,
            "app_version_code": req.appVersionCode,
        },
    )
    raise HTTPException(status_code=403, detail=APP_CONFIG_BLOCKED_MESSAGE)


@api_router.get("/config", response_model=AppConfigResponse)
def app_config(
    versionCode: Optional[int] = None,
    versionName: Optional[str] = None,
    installId: Optional[str] = None,
    firebaseUid: Optional[str] = None,
) -> AppConfigResponse:
    install_disabled = _install_or_user_disabled(installId, firebaseUid)
    return AppConfigResponse(
        ok=True,
        maintenanceMode=APP_CONFIG_MAINTENANCE_MODE,
        installDisabled=install_disabled,
        serverClassifyEnabled=APP_CONFIG_SERVER_CLASSIFY_ENABLED,
        minVersionCode=APP_CONFIG_MIN_VERSION_CODE,
        message=APP_CONFIG_BLOCKED_MESSAGE if install_disabled else APP_CONFIG_MESSAGE,
        updateUrl=APP_CONFIG_UPDATE_URL,
    )


@api_router.get("/health", response_model=HealthResponse)
def health() -> HealthResponse:
    return HealthResponse(
        status="ok",
        modelsLoaded=all(model is not None for model in _models()),
        groqModel=GROQ_MODEL,
    )


@api_router.post("/classify", response_model=ClassifyResponse)
def classify_api(request: ClassifyRequest, http_request: Request) -> ClassifyResponse:
    return _classify_impl(request, http_request)


def classify(request: ClassifyRequest) -> ClassifyResponse:
    return _classify_impl(request, None)


_SEMANTIC_REDACTION_TOKEN = re.compile(
    r"<(?:URL|EMAIL|DIGITS|SENDER):[^>]+>",
    re.IGNORECASE,
)


def _model_input_text(text: str) -> tuple[str, bool]:
    """Prevent privacy-redaction placeholders from becoming synthetic OTPs."""

    if not _SEMANTIC_REDACTION_TOKEN.search(text or ""):
        return text, False
    sanitized = _SEMANTIC_REDACTION_TOKEN.sub(" <REDACTED_VALUE> ", text or "")
    sanitized = re.sub(r"\d{4,}", " <REDACTED_NUMBER> ", sanitized)
    return re.sub(r"\s+", " ", sanitized).strip(), True


def _classify_impl(request: ClassifyRequest, http_request: Optional[Request]) -> ClassifyResponse:
    classification_started = time.perf_counter()
    if not APP_CONFIG_SERVER_CLASSIFY_ENABLED:
        raise HTTPException(status_code=503, detail="Server classification is temporarily unavailable.")
    _enforce_not_blocked(request)
    _enforce_classify_rate_limit(request, http_request)
    if not request.text or not request.text.strip():
        raise HTTPException(status_code=400, detail="Request text must not be empty.")

    reasons = []
    classification_path = "unclassified"
    intent_source = "none"
    intent_confidence: Optional[float] = None
    groq_prompt_tokens = 0
    groq_completion_tokens = 0
    model_text, semantic_redaction_present = _model_input_text(request.text)
    if semantic_redaction_present:
        reasons.append(
            "Privacy-redacted values excluded from OTP inference"
        )
    url_verdict_objects = URL_REPUTATION_CHECKER.check_text(request.text)
    url_verdicts = verdicts_to_api(url_verdict_objects)

    # Heuristics-first approach: Run heuristics before ML
    try:
        import sys
        from pathlib import Path
        # Add parent directory to path to import classification module
        sys.path.insert(0, str(Path(__file__).parent.parent))
        from classification.heuristic_classifier import HeuristicOtpClassifier
        heuristic_result = HeuristicOtpClassifier.classify(model_text, request.sender)
    except ImportError as e:
        # Fallback if module not available
        logger.warning(f"Heuristic classifier not available: {e}")
        heuristic_result = {"isOtp": False, "confidence": 0.0, "suggestedIntent": None, "reasons": []}

    # Build feature matrix for ML (sparse; LightGBM accepts CSR)
    feature_matrix = build_feature_matrix(model_text, request.sender)

    _, otp_model, phish_model = _models()
    phish_probs = phish_model.predict_proba(feature_matrix)[0]
    phish_prob = float(phish_probs[1])
    is_phishing_ml = phish_prob >= PHISH_THRESHOLD
    is_phishing = is_phishing_ml

    # OTP detection: Use heuristics if high confidence, otherwise use ML
    is_otp = False
    otp_intent = "NOT_OTP"
    isotp_prob = None  # Initialize to None, will be set if ML is used
    heuristic_veto = heuristic_confident_veto(heuristic_result)

    if heuristic_veto:
        classification_path = "heuristic_veto"
        reasons.extend(heuristic_result.get("reasons", []))
        reasons.append("Heuristic veto blocked ML is_otp override")
        reasons.append("Intent skipped because heuristic veto classified the message as NOT_OTP")
        logger.info("Heuristic OTP veto suppressed ML override")
    elif heuristic_result.get("isOtp") and heuristic_result.get("confidence", 0.0) > 0.8:
        # High confidence heuristic match - use it
        is_otp = True
        otp_intent = heuristic_result.get("suggestedIntent") or "NOT_OTP"
        classification_path = "heuristic_high_confidence"
        intent_source = "heuristic"
        intent_confidence = float(heuristic_result.get("confidence", 0.0) or 0.0)
        reasons.extend(heuristic_result.get("reasons", []))
        reasons.append(f"OTP detected by heuristics (confidence: {heuristic_result.get('confidence', 0.0):.2f})")
        logger.info("Using heuristic classification (high confidence)")
    else:
        # Low confidence or no heuristic match - use ML
        reasons.append("Heuristics inconclusive; falling back to ML is_otp score")
        isotp_probs = otp_model.predict_proba(feature_matrix)[0]
        isotp_prob = float(isotp_probs[1])
        is_otp = isotp_prob >= OTP_THRESHOLD
        classification_path = "lightgbm"
        reasons.append(f"is_otp LightGBM prob={isotp_prob:.3f} (threshold={OTP_THRESHOLD})")

        # If ML says no but heuristics suggest yes with medium confidence - trust heuristics
        if not is_otp and heuristic_result.get("isOtp") and heuristic_result.get("confidence", 0.0) > 0.5:
            is_otp = True
            otp_intent = heuristic_result.get("suggestedIntent") or "NOT_OTP"
            classification_path = "heuristic_medium_override"
            intent_source = "heuristic"
            intent_confidence = float(heuristic_result.get("confidence", 0.0) or 0.0)
            reasons.extend(heuristic_result.get("reasons", []))
            reasons.append(f"ML negative but heuristics positive (confidence: {heuristic_result.get('confidence', 0.0):.2f})")
            logger.info("Using heuristic classification (ML disagreed)")

    groq_full: Optional[GroqSmsFullResult] = None

    # Intent classification (only if OTP)
    if is_otp:
        # Use heuristic intent if available, otherwise use Groq
        if otp_intent == "NOT_OTP" or not otp_intent:
            try:
                groq_full = call_groq_full_classification(model_text, request.sender)
                otp_intent = groq_full.intent
                groq_prompt_tokens += groq_full.prompt_tokens
                groq_completion_tokens += groq_full.completion_tokens
                classification_path = f"{classification_path}+groq_intent"
                intent_source = "groq"
                reasons.append(f"Groq intent={otp_intent} ({groq_full.latency_ms:.0f} ms)")
            except Exception as exc:  # noqa: BLE001
                reasons.append(f"Groq intent failed: {exc}")
                # Fallback to heuristic intent if available
                if heuristic_result.get("suggestedIntent"):
                    otp_intent = heuristic_result.get("suggestedIntent")
                    intent_source = "heuristic_fallback"
                    intent_confidence = float(heuristic_result.get("confidence", 0.0) or 0.0)

        # Add security warnings based on intent
        if otp_intent == "BANK_OR_CARD_TXN_OTP":
            reasons.append("Bank/card OTP – approve only if you just initiated the transaction. Never share this code.")
        elif otp_intent in {"FINANCIAL_LOGIN_OTP", "APP_ACCOUNT_CHANGE_OTP", "UPI_TXN_OR_PIN_OTP"}:
            reasons.append("Sensitive account OTP – only enter inside your trusted app/site. Do not share with anyone.")
        elif otp_intent in {"DELIVERY_OR_SERVICE_OTP"}:
            reasons.append("Delivery OTP – share only with the delivery agent in person.")
    else:
        reasons.append("Intent skipped because message classified as NOT_OTP")

    is_phishing, final_phish_prob, phish_policy_reasons = _apply_phishing_policy(
        request.text,
        request.sender,
        is_otp,
        otp_intent,
        phish_prob,
        is_phishing_ml,
        PHISH_THRESHOLD,
        url_verdicts=url_verdicts,
        url_reputation_enforced=URL_REPUTATION_CHECKER.policy_enforced,
    )
    reasons.append(f"is_phishing LightGBM prob={phish_prob:.3f} (threshold={PHISH_THRESHOLD})")
    reasons.extend(phish_policy_reasons)

    phishing_danger_signals = _has_strong_phishing_danger_signal(
        request.text,
        request.sender,
        is_otp,
        otp_intent,
    )
    if is_phishing and is_otp and _should_suppress_otp_for_phishing(phishing_danger_signals):
        is_otp = False
        otp_intent = "NOT_OTP"
        reasons.append(
            "OTP suppressed because high-risk phishing signals indicate a credential-capture flow"
        )

    # Optional Groq phishing (off by default)
    if GROQ_PHISHING_MODE == "gray":
        in_band = PHISH_GRAY_LOW <= phish_prob < PHISH_GRAY_HIGH
        if in_band:
            try:
                if groq_full is not None:
                    is_phishing = groq_full.is_phishing
                    final_phish_prob = phish_prob if is_phishing else min(final_phish_prob, PHISH_GRAY_LOW)
                    reasons.append(f"Groq gray-band phishing={is_phishing} (from intent call)")
                else:
                    g2 = call_groq_phishing_light(model_text, request.sender)
                    groq_prompt_tokens += g2.prompt_tokens
                    groq_completion_tokens += g2.completion_tokens
                    is_phishing = g2.is_phishing
                    final_phish_prob = phish_prob if is_phishing else min(final_phish_prob, PHISH_GRAY_LOW)
                    reasons.append(f"Groq gray-band phishing={is_phishing} ({g2.latency_ms:.0f} ms)")
            except Exception as exc:  # noqa: BLE001
                reasons.append(f"Groq phishing (gray) failed: {exc}; kept ML")
                is_phishing = is_phishing_ml
                final_phish_prob = phish_prob
    elif GROQ_PHISHING_MODE == "veto" and is_phishing_ml:
        try:
            if groq_full is not None:
                is_phishing = is_phishing_ml and groq_full.is_phishing
                final_phish_prob = phish_prob if is_phishing else min(final_phish_prob, PHISH_GRAY_LOW)
                reasons.append(f"Groq phishing veto groq_phish={groq_full.is_phishing}")
            else:
                g2 = call_groq_phishing_light(model_text, request.sender)
                groq_prompt_tokens += g2.prompt_tokens
                groq_completion_tokens += g2.completion_tokens
                is_phishing = is_phishing_ml and g2.is_phishing
                final_phish_prob = phish_prob if is_phishing else min(final_phish_prob, PHISH_GRAY_LOW)
                reasons.append(f"Groq phishing veto groq_phish={g2.is_phishing} ({g2.latency_ms:.0f} ms)")
        except Exception as exc:  # noqa: BLE001
            reasons.append(f"Groq phishing veto failed: {exc}; kept ML")
            is_phishing = is_phishing_ml
            final_phish_prob = phish_prob

    total_latency_ms = (time.perf_counter() - classification_started) * 1000
    diagnostics = build_classification_diagnostics(
        subject_secret=DIAGNOSTICS_HMAC_SECRET,
        install_id=request.installId,
        firebase_uid=request.firebaseUid,
        client_ip=_client_ip(http_request),
        model_version=CLASSIFIER_MODEL_VERSION,
        model_path=CLASSIFIER_MODEL_PATH,
        model_source="lightgbm+heuristic_policy",
        classification_path=classification_path,
        intent_source=intent_source,
        total_latency_ms=round(total_latency_ms, 3),
        intent_confidence=intent_confidence,
        intent_abstained=bool(is_otp and otp_intent == "NOT_OTP"),
        intent_shadow=False,
        groq_prompt_tokens=groq_prompt_tokens,
        groq_completion_tokens=groq_completion_tokens,
        groq_model=GROQ_MODEL,
    )
    log_payload = {
        **diagnostics,
        "app_version_code": request.appVersionCode,
        "app_version_name": request.appVersionName,
        "message_length": len(request.text),
        "has_sender": bool(request.sender),
        "has_url": has_url_reference(request.text),
        "url_reputation_mode": URL_REPUTATION_CHECKER.mode,
        "url_reputation_statuses": sorted(
            {str(item.get("status") or "") for item in url_verdicts}
        ),
        "url_reputation_latency_ms": round(
            sum(float(item.get("latencyMs") or 0.0) for item in url_verdicts),
            3,
        ),
        "is_otp": is_otp,
        "is_phishing": is_phishing,
        "otp_intent": otp_intent,
        "phish_prob_raw": round(phish_prob, 6),
        "phish_prob_final": round(final_phish_prob, 6),
    }
    if isotp_prob is not None:
        log_payload["isotp_prob"] = round(isotp_prob, 6)

    if CLASSIFICATION_DIAGNOSTICS_ENABLED:
        _emit_structured_log("classification_diagnostics", log_payload)

    return ClassifyResponse(
        isOtp=is_otp,
        otpIntent=otp_intent,
        isPhishing=is_phishing,
        phishScore=final_phish_prob,
        reasons=reasons,
        linkVerdicts=url_verdicts,
    )


app.include_router(api_router)


@app.get("/")
def index():
    return {"status": "ok", "docs": "/docs"}
