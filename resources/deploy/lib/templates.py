"""Input workbooks: the contract an adapter declares, reading them against it, and writing templates.

A CONTRACT maps a workbook file name to {"sheet": name, "columns": [(name, type, description), ...], "key": column}.
The key is the column (or list of columns, for a sheet with one row per resource per day) that identifies a row.
Types: text, int, number, date, bool (yes/no). A description starting with '(optional)' makes the column optional.
"""
import datetime as dt
from pathlib import Path

import openpyxl
from openpyxl.styles import Font
from openpyxl.utils import get_column_letter

TRUE_WORDS = {"yes", "y", "true", "1", "x"}
FALSE_WORDS = {"no", "n", "false", "0", ""}


def optional(desc):
    return desc.lower().startswith("(optional)")


def _coerce(value, typ, where, problems):
    if value is None or (isinstance(value, str) and value.strip() == ""):
        return None
    try:
        if typ == "text":
            return str(value).strip()
        if typ == "int":
            f = float(value)
            if f != int(f):
                raise ValueError("not a whole number")
            return int(f)
        if typ == "number":
            return float(value)
        if typ == "date":
            if isinstance(value, dt.datetime):
                return value.date()
            if isinstance(value, dt.date):
                return value
            return dt.date.fromisoformat(str(value).strip()[:10])
        if typ == "bool":
            if isinstance(value, bool):
                return value
            s = str(value).strip().lower()
            if s in TRUE_WORDS:
                return True
            if s in FALSE_WORDS:
                return False
            raise ValueError("expected yes or no")
    except (ValueError, TypeError) as e:
        problems.append(f"{where}: {value!r} is not a {typ} ({e})")
        return None
    raise ValueError(f"unknown column type {typ}")


def read_workbooks(contract, inputs_dir):
    """Returns ({workbook: [row dicts]}, [problem strings]). Rows are empty when there are problems."""
    inputs_dir = Path(inputs_dir)
    inputs, problems = {}, []
    for wb_name, spec in contract.items():
        path = inputs_dir / wb_name
        if not path.is_file():
            problems.append(f"{wb_name}: missing from {inputs_dir}")
            continue
        wb = openpyxl.load_workbook(path, data_only=True, read_only=True)
        if spec["sheet"] not in wb.sheetnames:
            problems.append(f"{wb_name}: no sheet named '{spec['sheet']}' (found {', '.join(wb.sheetnames)})")
            continue
        ws = wb[spec["sheet"]]
        rows_iter = ws.iter_rows(values_only=True)
        header = [str(h).strip() if h is not None else "" for h in next(rows_iter, [])]
        cols = spec["columns"]
        missing = [c[0] for c in cols if c[0] not in header and not optional(c[2])]
        if missing:
            problems.append(f"{wb_name}/{spec['sheet']}: missing column(s) {', '.join(missing)}")
            continue
        idx = {h: i for i, h in enumerate(header)}
        rows, keys = [], set()
        for r, raw in enumerate(rows_iter, start=2):
            if raw is None or all(v is None or str(v).strip() == "" for v in raw):
                continue
            row = {}
            for name, typ, desc in cols:
                v = raw[idx[name]] if name in idx and idx[name] < len(raw) else None
                v = _coerce(v, typ, f"{wb_name} row {r} column {name}", problems)
                if v is None and not optional(desc):
                    problems.append(f"{wb_name} row {r}: column {name} is required")
                row[name] = v
            key = spec.get("key")
            if key:
                names = [key] if isinstance(key, str) else list(key)
                value = tuple(row.get(k) for k in names)
                if value in keys:
                    shown = value[0] if len(names) == 1 else value
                    problems.append(f"{wb_name} row {r}: duplicate {' + '.join(names)} {shown!r}")
                keys.add(value)
            rows.append(row)
        inputs[wb_name] = rows
    return (inputs if not problems else {}), problems


def _cell_value(v):
    if isinstance(v, bool):
        return "yes" if v else "no"
    return v


def write_workbooks(contract, rows_by_workbook, out_dir):
    """One workbook per contract entry: the data sheet with a bold header row, and a 'Columns' sheet explaining each column."""
    out_dir = Path(out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    for wb_name, spec in contract.items():
        wb = openpyxl.Workbook()
        ws = wb.active
        ws.title = spec["sheet"]
        names = [c[0] for c in spec["columns"]]
        ws.append(names)
        for cell in ws[1]:
            cell.font = Font(bold=True)
        for row in rows_by_workbook.get(wb_name, []):
            ws.append([_cell_value(row.get(n)) for n in names])
        for i, (name, typ, desc) in enumerate(spec["columns"], start=1):
            ws.column_dimensions[get_column_letter(i)].width = max(12, min(40, len(name) + 4))
            if typ == "date":
                for cell in ws[get_column_letter(i)][1:]:
                    cell.number_format = "yyyy-mm-dd"
        doc = wb.create_sheet("Columns")
        doc.append(["column", "type", "what goes here"])
        for cell in doc[1]:
            cell.font = Font(bold=True)
        for name, typ, desc in spec["columns"]:
            doc.append([name, typ if typ != "bool" else "yes/no", desc])
        doc.column_dimensions["A"].width = 26
        doc.column_dimensions["C"].width = 90
        wb.save(out_dir / wb_name)


def contract_markdown(contract):
    out = []
    for wb_name, spec in contract.items():
        out.append(f"### `{wb_name}`, sheet `{spec['sheet']}`\n")
        out.append("| column | type | what goes here |\n|---|---|---|")
        for name, typ, desc in spec["columns"]:
            out.append(f"| `{name}` | {typ if typ != 'bool' else 'yes/no'} | {desc} |")
        out.append("")
    return "\n".join(out)
