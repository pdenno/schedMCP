"""Self-tests: the seed instance (the one schedTBD accepted for pilot) still goes through every stage,
and the template workbooks rebuild it exactly. Run: .venv/bin/python -m unittest discover -s tests"""
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

from lib import mzn, templates  # noqa: E402
import adapter  # noqa: E402

SEED = json.loads((ROOT / "seed" / "instance.json").read_text())
EXPECTED = json.loads((ROOT / "seed" / "expected.json").read_text())


def seed_config():
    import tomllib
    with open(ROOT / "config.toml", "rb") as f:
        cfg = tomllib.load(f)
    # The seed was accepted under its own calendar; config.toml may since say otherwise for the shop.
    for k in ("planning_start", "shift_start_hour", "shift_hours"):
        cfg[k] = SEED.get(k, cfg.get(k))
    return cfg


class Templates(unittest.TestCase):
    def test_workbooks_rebuild_the_seed_instance(self):
        cfg = seed_config()
        with tempfile.TemporaryDirectory() as d:
            templates.write_workbooks(adapter.CONTRACT, adapter.seed(SEED, cfg), d)
            inputs, problems = templates.read_workbooks(adapter.CONTRACT, d)
        self.assertEqual(problems, [])
        self.assertEqual(adapter.needs_decision(inputs, cfg), [])
        rebuilt = adapter.build(inputs, cfg)
        for k in sorted(set(SEED) | set(rebuilt)):
            self.assertEqual(rebuilt.get(k), SEED.get(k), f"instance key {k} differs")


class Pipeline(unittest.TestCase):
    def test_seed_solves_to_the_accepted_objective(self):
        cfg = seed_config()
        res = mzn.solve(ROOT / "model" / "model.mzn", SEED, solver=cfg.get("solver", "cp-sat"),
                        time_limit_ms=int(cfg.get("time_limit_ms", 60000)))
        self.assertEqual(res["status"], "success", res["message"])
        self.assertEqual(res["objective"], EXPECTED["objective"])

    def test_post_processor_and_timeline(self):
        cfg = seed_config()
        payload = {"instance": SEED, "status": "success", "message": "seed", "solution": EXPECTED["solution"]}
        proc = subprocess.run([sys.executable, str(ROOT / "post" / "report.py")],
                              input=json.dumps(payload), capture_output=True, text=True, timeout=120)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertTrue(proc.stdout.strip())
        tl = adapter.timeline(SEED, EXPECTED["solution"], cfg)
        self.assertTrue(any(f["bars"] for f in tl["figures"]))
        for f in tl["figures"]:
            for b in f["bars"]:
                self.assertLessEqual(b["start_h"], b["end_h"])
                adapter.hour_to_datetime(b["start_h"], SEED, cfg)
                adapter.hour_to_datetime(b["end_h"], SEED, cfg, end=True)


class StressCases(unittest.TestCase):
    """The stress cases the solution survived in schedTBD's pilot rehearsal (tests/fixtures/stress-*.json):
    the solver must still behave as recorded, and the post-processor must still produce a report."""

    def test_fixtures_behave_as_recorded(self):
        fixtures = sorted((ROOT / "tests" / "fixtures").glob("stress-*.json"))
        if not fixtures:
            self.skipTest("no stress cases recorded")
        cfg = seed_config()
        for fx in fixtures:
            case = json.loads(fx.read_text())
            instance = case["instance"]
            with self.subTest(fixture=fx.name, note=case.get("note", "")):
                res = mzn.solve(ROOT / "model" / "model.mzn", instance, solver=cfg.get("solver", "cp-sat"),
                                time_limit_ms=int(cfg.get("time_limit_ms", 60000)))
                expected = case["expected_status"]
                if expected == "timeout":
                    self.assertIn(res["status"], ("success", "timeout"), res["message"])
                else:
                    self.assertEqual(res["status"], expected, res["message"])
                payload = {"instance": instance, "status": res["status"], "message": res["message"],
                           "solution": res["solution"]}
                proc = subprocess.run([sys.executable, str(ROOT / "post" / "report.py")],
                                      input=json.dumps(payload), capture_output=True, text=True, timeout=120)
                self.assertEqual(proc.returncode, 0, proc.stderr)
                self.assertTrue(proc.stdout.strip())


if __name__ == "__main__":
    unittest.main()
