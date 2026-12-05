#!/usr/bin/env python3
"""Verify Billing's display cache, financial price authority and Redis recovery.

Run only against this repository's local Compose project. The plan cache key is
cleared after deliberate stale-value injection; Redis is restarted in a finally
block. Every created PENDING subscription is cancelled before leaving its check.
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
CACHE_KEY = "billing:catalog:v1:plan_basic"


def compose(*arguments):
    return subprocess.run(["docker", "compose", *arguments], cwd=ROOT, check=True,
                          text=True, capture_output=True).stdout


def redis(*arguments):
    return compose("exec", "-T", "redis", "redis-cli", "--raw", *arguments).strip()


def wait_healthy(service):
    container = compose("ps", "-q", service).strip()
    assert container, f"No running container for {service}"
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
    prefix = "cache-" + uuid4().hex
    create = {"customerId": "cus_demo", "planId": "plan_basic", "startDate": today}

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
        document = json.loads(raw.decode("utf-8")) if raw else {}
        assert status in expected, f"{method} {path}: status={status}, body={document}"
        return document.get("data", document)

    def create_with_authoritative_price(key):
        created = request("POST", "/api/subscriptions", create, key)
        subscription_id = created["subscription"]["id"]
        try:
            assert created["subscription"]["status"] == "PENDING", created
            assert Decimal(str(created["snapshot"]["price"])) == Decimal("99.00"), created
            return subscription_id
        finally:
            cancelled = request("POST", "/api/subscriptions/" + subscription_id + "/cancel")
            assert cancelled["subscription"]["status"] == "CANCELLED", cancelled
            assert request("GET", "/api/invoices?subscriptionId=" + subscription_id) == []

    redis("DEL", CACHE_KEY)
    try:
        current = request("GET", "/api/plans/plan_basic")
        assert Decimal(str(current["price"])) == Decimal("99.00"), current
        cached = json.loads(redis("GET", CACHE_KEY))
        assert Decimal(str(cached["price"])) == Decimal("99.00"), cached
        ttl = int(redis("TTL", CACHE_KEY))
        assert 0 < ttl <= 300, ttl

        # Keep all non-price fields valid so this proves an actual cache hit.
        stale = dict(cached, price="0.01")
        assert redis("SET", CACHE_KEY, json.dumps(stale), "EX", "300") == "OK"
        display = request("GET", "/api/plans/plan_basic")
        assert Decimal(str(display["price"])) == Decimal("0.01"), display
        stale_subscription = create_with_authoritative_price("stale-cache-create")
    finally:
        redis("DEL", CACHE_KEY)

    # Redis is an optional display-cache dependency: browse reads must fall back
    # to Catalog, while financial writes keep using the uncached authority.
    try:
        compose("stop", "redis")
        started = time.monotonic()
        uncached = request("GET", "/api/plans/plan_basic")
        browse_seconds = round(time.monotonic() - started, 3)
        assert Decimal(str(uncached["price"])) == Decimal("99.00"), uncached
        health = json.loads(compose("exec", "-T", "billing-service", "wget", "-qO-",
                                    "http://127.0.0.1:8081/actuator/health"))
        assert health["status"] == "UP", health
        unavailable_subscription = create_with_authoritative_price("redis-down-create")
    finally:
        compose("start", "redis")
        wait_healthy("redis")
        redis("DEL", CACHE_KEY)

    try:
        # Container readiness and the application's asynchronous Redis reconnect
        # are distinct. Retry only display reads while waiting for cache writes.
        recovery_started = time.monotonic()
        deadline = recovery_started + 60
        while True:
            recovered = request("GET", "/api/plans/plan_basic")
            assert Decimal(str(recovered["price"])) == Decimal("99.00"), recovered
            restored_ttl = int(redis("TTL", CACHE_KEY))
            if 0 < restored_ttl <= 300:
                break
            assert restored_ttl == -2, restored_ttl
            if time.monotonic() >= deadline:
                raise AssertionError("Redis is healthy but Billing cache writes did not recover")
            time.sleep(2)
        recovery_seconds = round(time.monotonic() - recovery_started, 3)
    finally:
        redis("DEL", CACHE_KEY)

    print(json.dumps({
        "result": "PASS", "baseUrl": base, "businessDate": today,
        "cacheOwner": "billing-service", "cacheKey": CACHE_KEY,
        "populatedPrice": "99.00", "cacheTtlSeconds": ttl,
        "staleDisplayPrice": "0.01", "staleCacheCreateSnapshotPrice": "99.00",
        "staleCacheSubscriptionId": stale_subscription,
        "redisUnavailable": {"browsePrice": "99.00", "browseSeconds": browse_seconds,
                             "billingHealth": "UP", "createSnapshotPrice": "99.00",
                             "subscriptionId": unavailable_subscription},
        "redisRecovery": "healthy", "recoveredCacheTtlSeconds": restored_ttl,
        "billingCacheRecoverySeconds": recovery_seconds,
        "testSubscriptionsCancelled": True, "cacheKeyCleaned": True
    }, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
