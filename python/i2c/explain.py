"""Plain-language explanation for each case. The LLM explains; it never decides or moves money.

With no Anthropic credentials the explanation comes from a template, so the pipeline runs offline.
"""
import json
import os

from .config import LLM_MODEL

SYSTEM = ("You explain cash-application decisions to accounts-receivable analysts. "
          "Given a payment and the deterministic matcher's result, write two or three plain sentences: "
          "what the payment covered, any deductions or problems, and what happens next. "
          "Use only facts in the JSON. Amounts are in cents; write them as dollars.")


def _dollars(c: int) -> str:
    return f"${c / 100:,.2f}"


def template(case: dict) -> str:
    m = case["match"]
    apps = m.get("applications", [])
    parts = [f"Payment {case['payment_ref']} of {_dollars(case['amount_cents'])} from {case['customer_id']} "
             f"is a {m['exception_type'].replace('_', ' ')} (confidence {m['confidence']:.2f})."]
    if apps:
        parts.append(f"It applies to {len(apps)} invoice(s)"
                     + (f" with {_dollars(m['deduction_total_cents'])} of deductions sent to Deductions." if m["deduction_total_cents"] else "."))
    parts += m.get("notes", [])
    parts.append({"posted": "Posted automatically.", "needs_review": "Routed to an analyst.",
                  "awaiting_approval": "Waiting for a named approver because of the amount."}.get(case["status"], ""))
    return " ".join(p for p in parts if p)


def _has_credentials() -> bool:
    return any(os.environ.get(k) for k in ("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN"))


def explain(case: dict) -> str:
    if not _has_credentials() or os.environ.get("LLM_DISABLED") == "1":
        return template(case)
    import anthropic

    client = anthropic.Anthropic()
    try:
        resp = client.beta.messages.create(
            model=LLM_MODEL,
            max_tokens=1024,
            output_config={"effort": "low"},
            betas=["server-side-fallback-2026-07-01"],
            fallbacks="default",
            system=SYSTEM,
            messages=[{"role": "user", "content": json.dumps({k: case[k] for k in
                       ("payment_ref", "customer_id", "amount_cents", "status", "match")})}],
        )
    except anthropic.APIConnectionError:
        return template(case)
    except anthropic.APIStatusError as e:
        print(f"  explanation fell back to template (API {e.status_code})")
        return template(case)
    if resp.stop_reason == "refusal":
        return template(case)
    text = "".join(b.text for b in resp.content if b.type == "text").strip()
    return text or template(case)
