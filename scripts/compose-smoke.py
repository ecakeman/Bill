#!/usr/bin/env python3
"""Exercise the real Gateway -> Billing -> Customer/Catalog path.

Run after `docker compose up -d --build --wait`:
    python3 scripts/compose-smoke.py [--base-url http://localhost:8080]
The created demo subscription and auditable invoices are intentionally retained.
"""
import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
from decimal import Decimal
import json
import sys
import time
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen
from uuid import uuid4


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://localhost:8080")
    args = parser.parse_args()
    base = args.base_url.rstrip("/")
    prefix = "smoke-" + uuid4().hex
    today = datetime.now(timezone(timedelta(hours=8))).date().isoformat()

    def request(method, path, body=None, key=None, expected=(200, 201)):
        headers = {"Accept": "application/json"}
        if key:
            headers["Idempotency-Key"] = prefix + "-" + key
        payload = None if body is None else json.dumps(body).encode("utf-8")
        if payload is not None:
            headers["Content-Type"] = "application/json"
        req = Request(base + path, data=payload, headers=headers, method=method)
        try:
            with urlopen(req, timeout=30) as response:
                status, raw = response.status, response.read()
        except HTTPError as error:
            status, raw = error.code, error.read()
        result = json.loads(raw.decode("utf-8")) if raw else {}
        assert status in expected, f"{method} {path}: status={status}, body={result}"
        return result.get("data", result)

    # Only safe health reads are retried. Business writes use explicit idempotency.
    deadline = time.monotonic() + 120
    while True:
        try:
            assert request("GET", "/actuator/health")["status"] == "UP"
            break
        except (AssertionError, URLError, TimeoutError):
            if time.monotonic() >= deadline:
                raise
            time.sleep(2)

    create = {"customerId": "cus_demo", "planId": "plan_basic", "startDate": today}
    browsed_plan = request("GET", "/api/plans/plan_basic")
    assert Decimal(str(browsed_plan["price"])) == Decimal("99.00")
    assert request("GET", "/api/plans/plan_basic") == browsed_plan
    created = request("POST", "/api/subscriptions", create, "create")
    subscription_id = created["subscription"]["id"]
    sub_path = "/api/subscriptions/" + subscription_id
    assert created["subscription"]["status"] == "PENDING"
    assert Decimal(str(created["snapshot"]["price"])) == Decimal("99.00")
    invalid_limit = request("GET", "/api/invoices?subscriptionId=" + subscription_id + "&limit=abc",
                            expected=(400,))
    assert invalid_limit["error"]["code"] == "INVALID_REQUEST", invalid_limit
    missing_api = request("GET", "/api/no-such-resource", expected=(404,))
    assert missing_api["error"]["code"] == "NOT_FOUND", missing_api
    wrong_method = request("DELETE", sub_path, expected=(405,))
    assert wrong_method["error"]["code"] == "METHOD_NOT_ALLOWED", wrong_method
    replay = request("POST", "/api/subscriptions", create, "create")
    assert replay["subscription"]["id"] == subscription_id
    request("POST", "/api/subscriptions", {**create, "planId": "plan_pro"}, "create", (409,))

    active = request("POST", sub_path + "/activate")
    assert active["subscription"]["status"] == "ACTIVE"
    run_body = {"throughDate": today, "limit": 100}
    with ThreadPoolExecutor(max_workers=6) as pool:
        runs = list(pool.map(lambda _: request("POST", "/api/billing-runs", run_body), range(6)))
    assert all(not run["failures"] for run in runs), runs
    invoices = request("GET", "/api/invoices?subscriptionId=" + subscription_id)
    assert len(invoices) == 1, f"Concurrent billing created {len(invoices)} invoices"
    original_id = invoices[0]["id"]
    original_path = "/api/invoices/" + original_id
    original = request("GET", original_path)
    assert Decimal(str(original["invoice"]["total"])) == Decimal("109.00")
    assert len(original["items"]) == 2, original
    confirmed = request("POST", original_path + "/confirm")
    assert confirmed["invoice"]["status"] == "CONFIRMED"
    request("POST", original_path + "/void", {"reason": "must reject confirmed invoice"}, expected=(409,))

    upgrade = request("POST", sub_path + "/plan-changes", {"planId": "plan_pro"}, "upgrade")
    upgrade_invoice = upgrade["adjustment"]["invoice"]
    assert Decimal(str(upgrade_invoice["total"])) == Decimal("100.00")
    replay_upgrade = request("POST", sub_path + "/plan-changes", {"planId": "plan_pro"}, "upgrade")
    assert replay_upgrade["adjustment"]["invoice"]["id"] == upgrade_invoice["id"]
    request("POST", "/api/invoices/" + upgrade_invoice["id"] + "/confirm")
    downgrade = request("POST", sub_path + "/plan-changes", {"planId": "plan_basic"}, "downgrade")
    assert Decimal(str(downgrade["adjustment"]["invoice"]["total"])) == Decimal("-100.00")

    adjustment = request("POST", original_path + "/adjustments",
                         {"amount": "-3.00", "reason": "smoke independent correction"}, "adjust")
    assert Decimal(str(adjustment["invoice"]["total"])) == Decimal("-3.00")
    after = request("GET", original_path)
    assert after["invoice"] == confirmed["invoice"], "Confirmed invoice header changed"
    assert after["items"] == confirmed["items"], "Confirmed invoice items changed"
    assert any(row["adjustmentInvoiceId"] == adjustment["invoice"]["id"] for row in after["adjustments"])

    cancelled = request("POST", sub_path + "/cancel")
    assert cancelled["subscription"]["status"] == "ACTIVE"
    assert cancelled["subscription"]["cancelEffectiveDate"] == original["invoice"]["periodEnd"]
    before_repeat = request("GET", "/api/invoices?subscriptionId=" + subscription_id)
    request("POST", "/api/billing-runs", run_body)
    after_repeat = request("GET", "/api/invoices?subscriptionId=" + subscription_id)
    assert len(before_repeat) == len(after_repeat)
    history = request("GET", sub_path)["events"]
    assert len(history) >= 5, history
    pending = request("POST", "/api/subscriptions", create, "pending-cancel")
    pending_id = pending["subscription"]["id"]
    pending_cancelled = request("POST", "/api/subscriptions/" + pending_id + "/cancel")
    assert pending_cancelled["subscription"]["status"] == "CANCELLED"
    assert request("GET", "/api/invoices?subscriptionId=" + pending_id) == []

    print(json.dumps({
        "result": "PASS", "baseUrl": base, "businessDate": today,
        "subscriptionId": subscription_id, "originalInvoiceId": original_id,
        "invoiceCount": len(after_repeat),
        "checks": ["gateway and Feign service discovery", "Billing plan browsing cache",
                   "HTTP 400 invalid limit, 404 unknown API and 405 unsupported method",
                   "price snapshot", "request idempotency",
                   "6 concurrent billing runs", "monthly fee and setup fee", "invoice confirmation",
                   "confirmed invoice immutability", "upgrade and downgrade proration",
                   "linked independent adjustment", "period-end cancellation and audit history",
                   "pending cancellation without charge"]
    }, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        print(f"SMOKE FAILED: {error}", file=sys.stderr)
        raise
