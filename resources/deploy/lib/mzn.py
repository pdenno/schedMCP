"""Run MiniZinc on a model and a JSON instance, the way schedTBD does (--output-mode json)."""
import json
import os
import shutil
import subprocess
import tempfile
import time
from pathlib import Path


def minizinc_path():
    for candidate in (os.environ.get("MINIZINC_PATH"), shutil.which("minizinc"),
                      "/opt/minizinc/current/bin/minizinc", "/usr/local/bin/minizinc"):
        if candidate and Path(candidate).is_file():
            return candidate
    raise FileNotFoundError("minizinc was not found; set MINIZINC_PATH or put it on PATH (see README.md)")


def environment(mzn):
    """The environment minizinc runs in. The stdlib and solver directories are derived from where the
    binary is (<prefix>/share/minizinc), which beats a stale MZN_STDLIB_DIR or MZN_SOLVER_PATH in the
    user's shell: a wrong one makes every run fail with 'Cannot access include directory'."""
    env = dict(os.environ)
    share = Path(mzn).resolve().parent.parent / "share" / "minizinc"
    if (share / "std").is_dir():
        env["MZN_STDLIB_DIR"] = str(share)
    if (share / "solvers").is_dir():
        env["MZN_SOLVER_PATH"] = str(share / "solvers")
    return env


def version():
    mzn = minizinc_path()
    out = subprocess.run([mzn, "--version"], capture_output=True, text=True, env=environment(mzn)).stdout
    for tok in out.replace(",", " ").split():
        if tok[0].isdigit() and tok.count(".") >= 2:
            return tok
    return out.strip()


def _parse(stdout):
    """Solutions are JSON objects separated by '----------'; the trailer says how the search ended."""
    solutions, buf, trailer = [], [], None
    for line in stdout.splitlines():
        s = line.strip()
        if s == "----------":
            text = "\n".join(buf).strip()
            if text:
                solutions.append(json.loads(text))
            buf = []
        elif s.startswith("=====") and s.endswith("====="):
            trailer = s
        else:
            buf.append(line)
    return solutions, trailer


def solve(model_path, instance, solver="cp-sat", time_limit_ms=60000):
    """Returns {status, message, solution, objective, optimal, time_ms, stderr}.
    status is success (at least one solution), unsatisfiable, timeout (none in time), or error."""
    with tempfile.NamedTemporaryFile("w", suffix=".json", delete=False) as f:
        json.dump(instance, f)
        data_path = f.name
    mzn = minizinc_path()
    args = [mzn, "--output-mode", "json", "--output-objective",
            "--solver", solver, "--time-limit", str(time_limit_ms), "--data", data_path, str(model_path)]
    t0 = time.time()
    try:
        proc = subprocess.run(args, capture_output=True, text=True, timeout=time_limit_ms / 1000 + 60,
                              env=environment(mzn))
    finally:
        os.unlink(data_path)
    elapsed = int((time.time() - t0) * 1000)
    solutions, trailer = _parse(proc.stdout)
    if proc.returncode != 0 and not solutions:
        return {"status": "error", "message": proc.stderr.strip()[-2000:] or f"minizinc exit {proc.returncode}",
                "solution": None, "objective": None, "optimal": False, "time_ms": elapsed, "stderr": proc.stderr}
    if trailer == "=====UNSATISFIABLE=====":
        return {"status": "unsatisfiable", "message": "No feasible schedule exists for this instance.",
                "solution": None, "objective": None, "optimal": False, "time_ms": elapsed, "stderr": proc.stderr}
    if not solutions:
        return {"status": "timeout", "message": f"No solution within {time_limit_ms} ms ({trailer or 'no trailer'}).",
                "solution": None, "objective": None, "optimal": False, "time_ms": elapsed, "stderr": proc.stderr}
    best = solutions[-1]
    objective = best.pop("_objective", None)
    optimal = trailer == "=========="
    return {"status": "success",
            "message": f"Found {len(solutions)} solution(s)" + ("; proven optimal" if optimal else "; best within the time limit"),
            "solution": best, "objective": objective, "optimal": optimal, "time_ms": elapsed, "stderr": proc.stderr}
