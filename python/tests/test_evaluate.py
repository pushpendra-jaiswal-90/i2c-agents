from i2c.evaluate import norm


def test_norm_is_order_independent():
    a = [
        {"invoice_id": "INV-2", "applied_cents": 500, "deduction_cents": 0, "reason_code": None},
        {"invoice_id": "INV-1", "applied_cents": 1000, "deduction_cents": 50, "reason_code": "PROMO"},
    ]
    b = list(reversed(a))
    assert norm(a) == norm(b)


def test_norm_tolerates_missing_reason_code():
    a = [{"invoice_id": "INV-1", "applied_cents": 1000, "deduction_cents": 0}]
    b = [{"invoice_id": "INV-1", "applied_cents": 1000, "deduction_cents": 0, "reason_code": None}]
    assert norm(a) == norm(b)


def test_norm_distinguishes_different_applications():
    a = [{"invoice_id": "INV-1", "applied_cents": 1000, "deduction_cents": 0, "reason_code": None}]
    b = [{"invoice_id": "INV-1", "applied_cents": 1000, "deduction_cents": 50, "reason_code": "PROMO"}]
    assert norm(a) != norm(b)
