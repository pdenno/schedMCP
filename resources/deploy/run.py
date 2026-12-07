#!/usr/bin/env python3
"""The scheduler pipeline: read the shop's workbooks, build the instance, solve, report, draw.

Every run writes a directory runs/<timestamp>/ holding what went in and what came out, and points
runs/latest at it. The project-specific part is adapter.py; everything here is the same for every
scheduler schedTBD generates. See README.md.

Exit codes: 0 ran; 2 the inputs do not satisfy the contract (nothing was scheduled);
3 a person has to decide something first (see DECISIONS-NEEDED.txt); 4 the solver found no plan;
5 the solver or post-processor failed.
"""
import argparse
import datetime as dt
import json
import os
import subprocess
import sys
import tomllib
import webbrowser
from pathlib import Path

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT))

from lib import mzn, templates, render  # noqa: E402
import adapter  # noqa: E402


def load_config(path):
    with open(path, "rb") as f:
        cfg = tomllib.load(f)
    if cfg.get("planning_start", "auto") == "auto":
        today = dt.date.today()
        while today.weekday() >= 5:
            today += dt.timedelta(days=1)
        cfg["planning_start"] = today.isoformat()
    return cfg


def post_process(instance, result):
    """Run post/report.py the way schedTBD runs it: JSON on stdin, the report on stdout."""
    payload = {"instance": instance, "status": result["status"], "message": result["message"],
               "solution": result["solution"]}
    proc = subprocess.run([sys.executable, str(ROOT / "post" / "report.py")],
                          input=json.dumps(payload), capture_output=True, text=True, timeout=120)
    if proc.returncode != 0:
        return None, proc.stderr
    return proc.stdout, proc.stderr


def main():
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--config", default=str(ROOT / "config.toml"))
    ap.add_argument("--inputs", default=None, help="directory of input workbooks (default: config inputs_dir)")
    ap.add_argument("--seed", action="store_true", help="run on seed/instance.json instead of the workbooks (smoke test)")
    ap.add_argument("--planning-start", default=None, help="YYYY-MM-DD; overrides config.toml")
    ap.add_argument("--open", action="store_true", help="open the HTML report in a browser when done")
    ap.add_argument("--make-templates", action="store_true", help="write seed/templates/*.xlsx from seed/instance.json and stop")
    ap.add_argument("--describe-inputs", action="store_true", help="print the input contract as Markdown and stop")
    ap.add_argument("--write-expected", action="store_true", help="solve seed/instance.json and record the result in seed/expected.json for the self-tests")
    args = ap.parse_args()

    cfg = load_config(args.config)
    if args.planning_start:
        cfg["planning_start"] = args.planning_start

    if args.describe_inputs:
        print(templates.contract_markdown(adapter.CONTRACT))
        return 0

    if args.write_expected:
        seed_instance = json.loads((ROOT / "seed" / "instance.json").read_text())
        res = mzn.solve(ROOT / "model" / "model.mzn", seed_instance, solver=cfg.get("solver", "cp-sat"),
                        time_limit_ms=int(cfg.get("time_limit_ms", 60000)))
        if res["status"] != "success":
            print(f"the seed instance did not solve: {res['status']} {res['message']}")
            return 5
        (ROOT / "seed" / "expected.json").write_text(json.dumps(
            {"status": res["status"], "objective": res["objective"], "optimal": res["optimal"], "solution": res["solution"]}, indent=1))
        print(f"seed objective {res['objective']} ({'optimal' if res['optimal'] else 'not proven optimal'}) in {res['time_ms']} ms")
        return 0

    if args.make_templates:
        seed_instance = json.loads((ROOT / "seed" / "instance.json").read_text())
        seed_cfg = dict(cfg, **{k: seed_instance[k] for k in ("planning_start", "shift_start_hour", "shift_hours") if k in seed_instance})
        out = ROOT / "seed" / "templates"
        templates.write_workbooks(adapter.CONTRACT, adapter.seed(seed_instance, seed_cfg), out)
        print(f"wrote templates to {out}")
        return 0

    stamp = dt.datetime.now().strftime("%Y-%m-%d_%H%M%S")
    run_dir = ROOT / "runs" / stamp
    run_dir.mkdir(parents=True, exist_ok=True)

    if args.seed:
        instance = json.loads((ROOT / "seed" / "instance.json").read_text())
    else:
        inputs_dir = Path(args.inputs or ROOT / cfg.get("inputs_dir", "inputs"))
        inputs, problems = templates.read_workbooks(adapter.CONTRACT, inputs_dir)
        if problems:
            print("The inputs do not satisfy the contract; nothing was scheduled.\n")
            for p in problems:
                print("  - " + p)
            (run_dir / "INPUT-PROBLEMS.txt").write_text("\n".join(problems) + "\n")
            return 2
        decisions = adapter.needs_decision(inputs, cfg)
        if decisions:
            text = "\n".join(decisions) + "\n"
            (run_dir / "DECISIONS-NEEDED.txt").write_text(text)
            print("Someone has to decide these before a plan can be made:\n")
            print(text)
            print(f"Update the workbooks in {inputs_dir} and run again.")
            return 3
        instance = adapter.build(inputs, cfg)

    (run_dir / "instance.json").write_text(json.dumps(instance, indent=1))

    result = mzn.solve(ROOT / "model" / "model.mzn", instance, solver=cfg.get("solver", "cp-sat"),
                       time_limit_ms=int(cfg.get("time_limit_ms", 60000)))
    (run_dir / "solution.json").write_text(json.dumps(result, indent=1))
    print(f"solver: {result['status']} ({result['message']}) in {result['time_ms']} ms")
    if result["status"] == "error":
        print(result.get("stderr", ""))
        return 5

    report, err = post_process(instance, result)
    if report is None:
        print("The post-processor failed:\n" + err)
        (run_dir / "post-process.stderr.txt").write_text(err)
        return 5
    (run_dir / "report.txt").write_text(report)
    print()
    print(report)

    title = cfg.get("title", "Schedule")
    timeline = adapter.timeline(instance, result["solution"], cfg) if result["solution"] else None
    html = render.report_html(title, stamp, result, report, timeline,
                              lambda h, end=False: adapter.hour_to_datetime(h, instance, cfg, end=end), cfg)
    (run_dir / "report.html").write_text(html)

    latest = ROOT / "runs" / "latest"
    if latest.is_symlink() or latest.exists():
        latest.unlink()
    os.symlink(run_dir.name, latest)
    print(f"\nwritten to {run_dir}")

    if args.open:
        webbrowser.open((run_dir / "report.html").as_uri())
    return 0 if result["solution"] else 4


if __name__ == "__main__":
    sys.exit(main())
