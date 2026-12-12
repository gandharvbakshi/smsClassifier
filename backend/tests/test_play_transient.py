"""Transient Play failure contract, including an HTTP response followed by timeout."""
import pytest
from google_auth_httplib2 import AuthorizedHttp
from httplib2 import Response
from backend.classification import purchase_transport as pt


@pytest.mark.parametrize("status,method,after,spent,expected", [
    (502,"GET",False,0,2), (503,"GET",False,0,2), (504,"GET",False,0,2),
    (503,"POST",False,0,1), (503,"GET",True,0,1), (503,"GET",False,4.99,1),
    (400,"GET",False,0,1), (401,"GET",False,0,1), (403,"GET",False,0,1),
    (404,"GET",False,0,1), (429,"GET",False,0,1), (200,"GET",False,0,1),
])
def test_response_retry(monkeypatch, status, method, after, spent, expected):
    now, calls = [10.0], []
    def send(*args, **kwargs):
        calls.append(pt._ANDROID_PUBLISHER_DEADLINE.get())
        now[0] += spent
        response = Response(dict(status=str(status if len(calls) == 1 else 200)))
        if after:
            response["retry-after"] = "60"
        return response, b"ok"
    monkeypatch.setattr(AuthorizedHttp, "request", send)
    http = pt.AndroidPublisherTransport(credentials_factory=object, build_fn=lambda *a,**kw:kw["http"],
                                        clock=lambda:now[0]).service()
    response, _ = http.request("https://example.invalid/", method=method)
    assert response.status == (200 if expected == 2 else status)
    assert calls == [15.0]*expected
    assert pt._ANDROID_PUBLISHER_DEADLINE.get() is None


@pytest.mark.parametrize("first_timeout,second_timeout", [(True,False), (False,False), (False,True)])
def test_gateway_timeout_shared_budget(monkeypatch, first_timeout, second_timeout):
    calls = []
    def send(*args, **kwargs):
        calls.append(1)
        if (first_timeout,second_timeout)[len(calls)-1]:
            raise TimeoutError()
        return Response({"status":"503"}), b"unavailable"
    monkeypatch.setattr(AuthorizedHttp, "request", send)
    http = pt.AndroidPublisherTransport(credentials_factory=object, build_fn=lambda *a,**kw:kw["http"],
                                        clock=lambda:0.0).service()
    if second_timeout:
        with pytest.raises(TimeoutError):
            http.request("https://example.invalid/")
    else:
        assert http.request("https://example.invalid/")[0].status == 503
    assert len(calls) == 2
    assert pt._ANDROID_PUBLISHER_DEADLINE.get() is None
