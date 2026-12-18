import os

from i2c.explain import _dollars, template


def _case(status="posted", apps=None, deduction_total=0, notes=None, exc="clean", conf=0.99):
    return {
        "payment_ref": "BREF0001",
        "customer_id": "RTL-001",
        "amount_cents": 123_456,
        "status": status,
        "match": {
            "exception_type": exc,
            "confidence": conf,
            "applications": apps if apps is not None else [],
            "deduction_total_cents": deduction_total,
            "notes": notes or [],
        },
    }


def test_dollars_formats_cents_with_thousands_separator():
    assert _dollars(0) == "$0.00"
    assert _dollars(5) == "$0.05"
    assert _dollars(123_456) == "$1,234.56"
    assert _dollars(48_731_042) == "$487,310.42"


def test_template_clean_posted():
    s = template(_case(status="posted", apps=[{"invoice_id": "INV-1"}]))
    assert "BREF0001" in s
    assert "$1,234.56" in s
    assert "RTL-001" in s
    assert "clean" in s
    assert "1 invoice(s)" in s
    assert "Posted automatically." in s


def test_template_short_pay_with_deductions_and_notes():
    s = template(_case(
        exc="short_pay",
        apps=[{"invoice_id": "A"}, {"invoice_id": "B"}],
        deduction_total=500,
        notes=["transposition fixed"],
        status="needs_review",
    ))
    assert "short pay" in s
    assert "2 invoice(s)" in s
    assert "$5.00 of deductions" in s
    assert "transposition fixed" in s
    assert "Routed to an analyst." in s


def test_template_awaiting_approval_without_apps():
    s = template(_case(status="awaiting_approval", apps=[]))
    assert "invoice(s)" not in s
    assert "Waiting for a named approver" in s


def test_template_unknown_status_omits_disposition_line():
    s = template(_case(status="weird-state"))
    assert "Posted automatically." not in s
    assert "Routed to an analyst." not in s
    assert "Waiting for a named approver" not in s


def test_explain_uses_template_when_no_credentials(monkeypatch):
    from i2c import explain as mod

    for k in ("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN"):
        monkeypatch.delenv(k, raising=False)
    monkeypatch.setenv("LLM_DISABLED", "1")
    case = _case()
    assert mod.explain(case) == mod.template(case)
