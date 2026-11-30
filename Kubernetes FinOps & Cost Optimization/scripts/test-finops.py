from copy import deepcopy
from datetime import datetime, timedelta, timezone
from email.message import Message
from io import BytesIO
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
from urllib.error import URLError
from urllib.response import addinfourl
from finops import analyze, from_opencost, idle_plan, main, number, scale_plan, write_html, OPT_IN


def allocation_response(url, *, location=None, payload=None):
    headers = Message()
    if location is not None:
        headers["Location"] = location
    response = addinfourl(BytesIO(json.dumps(payload).encode()), headers, url, 302 if location else 200)
    response.msg = "Found" if location else "OK"
    return response


class FinopsTests(unittest.TestCase):
    def setUp(self):
        self.data = json.loads((Path(__file__).parents[1] / "demo/allocation.json").read_text())

    def test_chargeback_budget_anomaly_and_recommendation(self):
        result = analyze(self.data, {"team:sales": 10})
        self.assertEqual(result["chargeback"]["team:sales"], 16)
        self.assertEqual(result["chargeback"]["namespace:store"], 16)
        self.assertEqual(len(result["anomalies"]), 1)
        self.assertEqual(result["recommendations"][0]["cpu_request_m"], 150)
        self.assertEqual(result["recommendations"][0]["memory_request_mib"], 275)
        self.assertEqual(len(result["budget_alerts"]), 1)

    def test_duplicates_nonfinite_and_partial_windows_rejected(self):
        for value in (float("nan"), float("inf"), -1, True, "3"):
            with self.assertRaises(ValueError):
                number(value)
        self.data["allocations"].append(deepcopy(self.data["allocations"][0]))
        with self.assertRaises(ValueError):
            analyze(self.data, {})
        self.data["window_hours"] = 1
        with self.assertRaises(ValueError):
            analyze(self.data, {})

    def test_missing_peaks_do_not_invent_recommendations(self):
        for row in self.data["allocations"]:
            row.pop("cpu_p95_m")
        self.assertEqual(analyze(self.data, {})["recommendations"], [])

    def test_idle_requires_fresh_complete_evidence(self):
        now = datetime.now(timezone.utc)
        with self.assertRaises(ValueError):
            idle_plan(self.data, "research", "notebook", now=now)
        self.data["captured_at"] = now.isoformat()
        self.assertEqual(idle_plan(self.data, "research", "notebook", now=now)["idle_hours"], 48)
        self.data["allocations"][2]["requests_last_24h"] = 1
        with self.assertRaises(ValueError):
            idle_plan(self.data, "research", "notebook", now=now)

    def test_atomic_scale_and_restore_guard_concurrent_change(self):
        current = {"metadata": {"uid": "u1", "resourceVersion": "v1", "labels": {OPT_IN: "true"}},
                   "spec": {"replicas": 2}}
        patch = scale_plan(current)
        self.assertEqual(patch[1]["value"], "v1")
        self.assertEqual(patch[-1]["value"], 0)
        current["spec"]["replicas"] = 0
        self.assertEqual(scale_plan(current, restore={"uid": "u1", "replicas": 2})[-1]["value"], 2)
        with self.assertRaises(ValueError):
            scale_plan(current, restore={"uid": "different", "replicas": 2})
        current["metadata"]["labels"] = {}
        with self.assertRaises(ValueError):
            scale_plan(current)

    def test_opencost_import_does_not_claim_average_is_p95(self):
        allocation = {"properties": {"cluster": "c", "namespace": "n", "controller": "d",
                                     "labels": {"team": "t"}},
                      "totalCost": 2, "cpuCoreUsageAverage": .5,
                      "window": {"start": "2026-01-01T00:00:00Z", "end": "2026-01-02T00:00:00Z"}}
        result = from_opencost({"code": 200, "data": [{"a": allocation}]})
        self.assertEqual(analyze(result, {})["chargeback"]["team:t"], 2)
        self.assertNotIn("cpu_p95_m", result["allocations"][0])
        with self.assertRaises(ValueError):
            from_opencost({"code": 500, "data": []})

    def test_html_escapes_untrusted_labels(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "report.html"
            write_html({"source": "<script>alert(1)</script>"}, path)
            self.assertNotIn("<script>", path.read_text())

    def test_collect_blocks_remote_http_before_requesting_it(self):
        base = "https://cost.example"
        for redirects in (["http://cost.example/final"], ["/next", "http://cost.example/final"]):
            with self.subTest(redirects=redirects), tempfile.TemporaryDirectory() as folder:
                output = Path(folder) / "allocation.json"
                responses = [allocation_response(base + path, location=location)
                             for path, location in zip(("/allocation", "/next"), redirects)]
                with patch.object(sys, "argv", ["finops.py", "collect", "--url", base, "--output", str(output)]):
                    with patch("urllib.request.AbstractHTTPHandler.do_open", side_effect=responses) as transport:
                        with self.assertRaisesRegex(URLError, "OpenCost redirects require HTTPS"):
                            main()
                self.assertEqual(transport.call_count, len(redirects))
                self.assertFalse(output.exists())

    def test_collect_saves_snapshot_after_allowed_relative_redirect(self):
        for base in ("https://cost.example", "http://127.0.0.1:9003"):
            with self.subTest(base=base), tempfile.TemporaryDirectory() as folder:
                output = Path(folder) / "allocation.json"
                payload = {"code": 200, "data": [{"workload": {"totalCost": 2, "window": {
                    "start": "2026-01-01T00:00:00Z", "end": "2026-01-02T00:00:00Z"}}}]}
                responses = [allocation_response(base + "/allocation", location="/final?window=7d"),
                             allocation_response(base + "/final?window=7d", payload=payload)]
                with patch.object(sys, "argv", ["finops.py", "collect", "--url", base, "--output", str(output)]):
                    with patch("urllib.request.AbstractHTTPHandler.do_open", side_effect=responses) as transport:
                        main()
                self.assertEqual(transport.call_args.args[1].full_url, base + "/final?window=7d")
                self.assertEqual(json.loads(output.read_text())["allocations"][0]["cost"], 2)


if __name__ == "__main__":
    unittest.main()
