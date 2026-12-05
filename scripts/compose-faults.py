#!/usr/bin/env python3
"""Stop local reference services, verify failure isolation, then restore them.

Run only against this repository's local Compose project. All stopped services
are restarted in finally blocks. Test-created subscriptions remain auditable.
"""
import argparse
from datetime import datetime, timedelta, timezone
from decimal import Decimal
import json
from pathlib import Path
import subprocess
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen
from uuid import uuid4


ROOT = Path(__file__).resolve().parent.parent


def compose(*arguments):
    return subprocess.run(["docker", "compose", *arguments], cwd=ROOT, check=True,
                          text=True, capture_output=True).stdout


def wait_healthy(service):
    container = compose("ps", "-q", service).strip()
    deadline = time.monotonic() + 120
    while time.monotonic() < deadline:
        status = subprocess.run(["docker", "inspect", "--format", "{{.State.Health.Status}}", container],
                                check=True, text=True, capture_output=True).stdout.strip()
        if status == "healthy":
            return
        time.sleep(2)
    raise AssertionError(f"{service} did not become healthy")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://localhost:8080")
    args = parser.parse_args()
    base = args.base_url.rstrip("/")
    today = datetime.now(timezone(timedelta(hours=8))).date().isoformat()
    prefix = "fault-" + uuid4().hex
    create = {"customerId": "cus_demo", "planId": "plan_basic", "startDate": today}

    def request(method, path, body=None, key=None):
        headers = {"Accept": "application/json"}
        if key:
            headers["Idempotency-Key"] = prefix + "-" + key
        payload = None if body is None else json.dumps(body).encode()
        if payload:
            headers["Content-Type"] = "application/json"
        req = Request(base + path, data=payload, headers=headers, method=method)
        try:
            with urlopen(req, timeout=30) as response:
                status, raw = response.status, response.read()
        except HTTPError as error:
            status, raw = error.code, error.read()
        document = json.loads(raw)
        return status, document.get("data", document)

    def create_ok(key):
        status, value = request("POST", "/api/subscriptions", create, key)
        assert status in (200, 201), (status, value)
        return value["subscription"]["id"]

    existing = create_ok("existing")
    assert request("POST", f"/api/subscriptions/{existing}/activate")[0] == 200
    change_path = f"/api/subscriptions/{existing}/plan-changes"
    change_body = {"planId": "plan_pro"}
    status, change = request("POST", change_path, change_body, "saved-change")
    assert status == 200, change
    adjustment_id = change["adjustment"]["invoice"]["id"]
    checks = []
    for service, key in [("catalog-service", "catalog-recovery"), ("customer-service", "customer-recovery")]:
        due = create_ok(key + "-due")
        compose("stop", service)
        try:
            timings = []
            for _ in range(4):
                started = time.monotonic()
                status, value = request("POST", "/api/subscriptions", create, key)
                timings.append(round(time.monotonic() - started, 3))
                assert status == 503, (service, status, value)
                assert value["error"]["code"] == "DEPENDENCY_UNAVAILABLE", value
            if service == "catalog-service":
                for sub, expected, code in [(str(uuid4()), 404, "NOT_FOUND"), (due, 409, "STATE_CONFLICT")]:
                    status, rejected = request("POST", f"/api/subscriptions/{sub}/plan-changes",
                                               change_body, "ineligible-" + sub)
                    assert status == expected and rejected["error"]["code"] == code, rejected
            # Activation uses local facts; even an automatic run from here is inside the outage.
            assert request("POST", f"/api/subscriptions/{due}/activate")[0] == 200
            # A completed create and plan change can both replay during a real dependency outage.
            assert create_ok("existing") == existing
            status, replay = request("POST", change_path, change_body, "saved-change")
            assert status == 200 and replay["adjustment"]["invoice"]["id"] == adjustment_id, replay
            status, conflict = request("POST", change_path, {"planId": "plan_basic"}, "saved-change")
            assert status == 409 and conflict["error"]["code"] == "STATE_CONFLICT", conflict
            status, value = request("POST", "/api/billing-runs", {"throughDate": today, "limit": 100})
            assert status == 200 and not value["failures"], value
            status, due_invoices = request("GET", "/api/invoices?subscriptionId=" + due)
            assert status == 200 and len(due_invoices) == 1, due_invoices
            assert Decimal(str(due_invoices[0]["total"])) == Decimal("109.00"), due_invoices
            status, invoices = request("GET", "/api/invoices?subscriptionId=" + existing)
            assert status == 200 and len(invoices) == 2, invoices
            periodic, = [invoice for invoice in invoices if invoice["invoiceType"] == "PERIODIC"]
            adjustment, = [invoice for invoice in invoices if invoice["invoiceType"] == "ADJUSTMENT"]
            assert Decimal(str(periodic["total"])) == Decimal("109.00"), invoices
            assert adjustment["id"] == adjustment_id and adjustment["originalInvoiceId"] == periodic["id"]
            checks.append({"service": service, "unavailableStatuses": [503] * 4,
                           "requestSeconds": timings, "snapshotBilling": "PASS",
                           "completedCreateReplay": "PASS", "completedChangeReplay": "PASS",
                           "changedPayloadConflict": 409})
            if service == "catalog-service":
                checks[-1]["missingAndPendingChangeStatuses"] = [404, 409]
        finally:
            compose("start", service)
            wait_healthy(service)

        # The failed lookup left its key available. The same request can now complete.
        deadline = time.monotonic() + 90
        while True:
            status, recovered = request("POST", "/api/subscriptions", create, key)
            if status in (200, 201):
                break
            assert status == 503, (status, recovered)
            if time.monotonic() >= deadline:
                raise AssertionError(f"{service} recovered but Billing did not recover")
            time.sleep(2)
        recovered_id = recovered["subscription"]["id"]
        status, cancelled = request("POST", f"/api/subscriptions/{recovered_id}/cancel")
        assert status == 200 and cancelled["subscription"]["status"] == "CANCELLED"
        assert request("POST", f"/api/subscriptions/{due}/cancel")[0] == 200
        checks[-1]["sameKeyRecovery"] = "PASS"

    assert request("POST", f"/api/subscriptions/{existing}/cancel")[0] == 200
    print(json.dumps({"result": "PASS", "businessDate": today, "checks": checks}, indent=2))


if __name__ == "__main__":
    main()
