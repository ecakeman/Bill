#!/usr/bin/env python3
"""Publish and verify an example Nacos configuration in the local Compose environment.

python3 scripts/nacos-config.py publish   # after Nacos is healthy, before starting Customer
python3 scripts/nacos-config.py verify    # after Customer is healthy
"""
import argparse
import json
from pathlib import Path
import subprocess


ROOT = Path(__file__).resolve().parent.parent


def compose(*arguments, input_text=None):
    return subprocess.run(["docker", "compose", "exec", "-T", *arguments], cwd=ROOT,
                          input=input_text, text=True, check=True, capture_output=True).stdout


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["publish", "verify"])
    args = parser.parse_args()
    if args.action == "publish":
        source = (ROOT / "infra/nacos/customer-service.yaml").read_text(encoding="utf-8")
        result = json.loads(compose("nacos", "curl", "-fsS", "-X", "POST",
                                    "http://127.0.0.1:8848/nacos/v3/admin/cs/config",
                                    "--data-urlencode", "dataId=customer-service.yaml",
                                    "--data-urlencode", "groupName=DEFAULT_GROUP",
                                    "--data-urlencode", "namespaceId=public",
                                    "--data-urlencode", "type=yaml",
                                    "--data-urlencode", "content@-", input_text=source))
        assert result.get("code") == 0 and result.get("data") is True, result
        print("PASS: published customer-service.yaml to Nacos DEFAULT_GROUP/public")
        print("Start or restart customer-service, then run this script with verify.")
    else:
        result = json.loads(compose("customer-service", "wget", "-qO-",
                                    "http://127.0.0.1:8082/actuator/info"))
        assert result.get("config", {}).get("source") == "nacos", result
        print("PASS: Customer /actuator/info confirms configuration was loaded from Nacos")


if __name__ == "__main__":
    main()
