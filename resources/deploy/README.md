# {{TITLE}}

A scheduling tool built with schedTBD from the project "{{PROJECT_NAME}}". It reads a few workbooks
you keep up to date, works out a plan with MiniZinc, and writes a report and charts.

## Running it

Double-click **{{TITLE}}** on the desktop (or run `bin/run-scheduler.sh`). A window shows the
plan as text and the charts open in your browser. Each run is kept under `runs/<date_time>/`
and `runs/latest` always points at the newest:

| file | what it is |
|---|---|
| `report.txt` | the plan and the recovery advice, as text |
| `report.html` | the same plan with Gantt and load charts |
| `instance.json` | exactly what the solver was given (for questions later) |
| `solution.json` | exactly what the solver answered |
| `INPUT-PROBLEMS.txt` | present when the workbooks could not be read; nothing was scheduled |
| `DECISIONS-NEEDED.txt` | present when a person has to decide something before a plan can be made |

## The workbooks in `inputs/`

Keep these current; the plan is only as good as they are. The first time, `install.sh` copies
templates in from `seed/templates/`, filled with the example data schedTBD was developed on. Each
workbook has a `Columns` sheet saying what every column means. Rows that are entirely blank are
ignored. Yes/no columns accept yes, no, y, n, true, false, 1, 0.

{{INPUTS}}

## Settings: `config.toml`

| setting | meaning |
|---|---|
| `planning_start` | `"auto"` (today, or next Monday on a weekend) or a date `"YYYY-MM-DD"` |
| `shift_start_hour`, `shift_hours` | the working day the plan is laid out in |
| `horizon_days` | how far ahead the plan looks |
| `reschedule` | how often you are expected to run it |
| `solver`, `time_limit_ms` | the MiniZinc solver and how long it may think |

## When it stops instead of planning

- **"The inputs do not satisfy the contract"**: a workbook, sheet or column is missing, or a cell
  holds the wrong kind of value. The message names the row and column. Fix it and run again.
- **"Someone has to decide these"**: the workbooks describe a situation the tool will not guess at
  (for example a job whose readiness is not known). Decide, update the workbook, run again.
- **"No feasible schedule"**: the capacity in the workbooks cannot do the work as entered. The
  report says what is overloaded and what recourse to consider.

## Installing on another computer

Needs MiniZinc {{MINIZINC_VERSION}} or newer (https://www.minizinc.org/software.html) and Python 3.11 or
newer. Copy this directory, run `./install.sh`, and it checks both, sets up `.venv/`, installs the
desktop icon, and runs the self-tests. Built and tested with MiniZinc {{MINIZINC_VERSION}}, Python
{{PYTHON_VERSION}}, solver `{{SOLVER}}`, on {{OS}}.

## What is what

| path | role | who changes it |
|---|---|---|
| `model/model.mzn` | the MiniZinc model (what a good plan is) | schedTBD |
| `adapter.py` | workbooks in, instance out; charts layout | schedTBD |
| `post/report.py` | turns the solver's answer into the plan and advice | schedTBD |
| `run.py`, `lib/` | the pipeline, the same for every schedTBD scheduler | schedTBD |
| `seed/` | the example instance and templates the tool was accepted on; the self-tests use them | schedTBD |
| `config.toml` | operating settings | you |
| `inputs/` | your workbooks; never committed, never leave this computer | you |
| `runs/` | every plan ever made here; never committed | the tool |

schedTBD records every change it makes to this repository as a git commit and in its own project
record. Your `inputs/` and `runs/` are ignored by git so an update never touches them.
