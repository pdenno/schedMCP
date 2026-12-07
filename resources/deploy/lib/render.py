"""The HTML report: the post-processor's text plus charts drawn from the adapter's timeline.

A timeline is {"figures": [...], "load": {...} or None}. A figure is
{"title": str, "bars": [{"lane": str, "label": str, "start_h": int, "end_h": int, "kind": str, "text": str}],
 "milestones": [{"lane": str, "at_h": int, "label": str}]}. Bars are drawn per lane, colored by kind.
A load is {"title": str, "days": [labels], "series": {name: [hours per day]}, "capacity": number, "unit": str}.
"""
import html

import plotly.graph_objects as go

KIND_COLORS = ["#4C78A8", "#F58518", "#54A24B", "#E45756", "#72B7B2", "#B279A2", "#FF9DA6", "#9D755D"]
DAYS = ["mon", "tue", "wed", "thu", "fri", "sat", "sun"]


def rangebreaks(cfg):
    """The parts of the calendar the plan does not use, so a bar that ends Monday morning is not drawn
    across the weekend and the night: config.toml's working_days (default Mon-Fri) and, when the plan
    counts the hours of one shift, the hours outside shift_start_hour .. shift_start_hour + shift_hours."""
    cfg = cfg or {}
    working = {str(d).lower()[:3] for d in cfg.get("working_days", ["Mon", "Tue", "Wed", "Thu", "Fri"])}
    breaks = []
    off = [d for d in DAYS if d not in working]
    i = 0
    while i < len(off):
        j = i
        while j + 1 < len(off) and DAYS.index(off[j + 1]) == DAYS.index(off[j]) + 1:
            j += 1
        breaks.append(dict(bounds=[off[i], DAYS[(DAYS.index(off[j]) + 1) % 7]]))
        i = j + 1
    start, hours = cfg.get("shift_start_hour"), cfg.get("shift_hours")
    if isinstance(start, (int, float)) and isinstance(hours, (int, float)) and 0 < hours < 24:
        end = (start + hours) % 24
        if end != start:
            breaks.append(dict(bounds=[end, start], pattern="hour"))
    return breaks


def _gantt(fig_spec, h2dt, breaks=None):
    bars = fig_spec["bars"]
    lanes = []
    for b in bars:
        if b["lane"] not in lanes:
            lanes.append(b["lane"])
    kinds = []
    for b in bars:
        if b["kind"] not in kinds:
            kinds.append(b["kind"])
    fig = go.Figure()
    for k, kind in enumerate(kinds):
        ks = [b for b in bars if b["kind"] == kind]
        starts = [h2dt(b["start_h"]) for b in ks]
        ends = [h2dt(b["end_h"], end=True) for b in ks]
        fig.add_trace(go.Bar(
            name=kind, orientation="h",
            y=[b["lane"] for b in ks],
            base=starts,
            x=[(e - s).total_seconds() * 1000 for s, e in zip(starts, ends)],
            text=[b.get("label", "") for b in ks], textposition="inside", insidetextanchor="start",
            hovertext=[f"{b.get('label', '')}<br>{s:%a %m/%d %H:%M} to {e:%a %m/%d %H:%M}<br>{b.get('text', '')}"
                       for b, s, e in zip(ks, starts, ends)],
            hoverinfo="text", marker_color=KIND_COLORS[k % len(KIND_COLORS)]))
    for m in fig_spec.get("milestones", []):
        when = h2dt(m["at_h"], end=True)
        fig.add_trace(go.Scatter(x=[when], y=[m["lane"]], mode="markers", name=m.get("label", "milestone"),
                                 marker=dict(symbol="diamond", size=12, color="#333"), showlegend=False,
                                 hovertext=f"{m.get('label', '')} {when:%a %m/%d}", hoverinfo="text"))
    fig.update_layout(title=fig_spec["title"], barmode="overlay", height=max(300, 28 * len(lanes) + 120),
                      xaxis=dict(type="date", tickformat="%a %m/%d", rangebreaks=breaks or []),
                      yaxis=dict(autorange="reversed"),
                      margin=dict(l=10, r=10, t=50, b=10), legend=dict(orientation="h"))
    return fig


def _load(load_spec):
    fig = go.Figure()
    for name, hours in load_spec["series"].items():
        fig.add_trace(go.Bar(name=name, x=load_spec["days"], y=hours))
    cap = load_spec.get("capacity")
    if cap is not None:
        fig.add_trace(go.Scatter(name="capacity", x=load_spec["days"], y=[cap] * len(load_spec["days"]),
                                 mode="lines", line=dict(color="#333", dash="dash")))
    fig.update_layout(title=load_spec["title"], barmode="stack", height=360,
                      yaxis_title=load_spec.get("unit", "hours"), margin=dict(l=10, r=10, t=50, b=10),
                      legend=dict(orientation="h"))
    return fig


def report_html(title, stamp, result, report_text, timeline, h2dt, cfg=None):
    parts = [f"<!doctype html><html><head><meta charset='utf-8'><title>{html.escape(title)}</title>",
             "<style>body{font-family:sans-serif;margin:16px;max-width:1400px}pre{background:#f6f6f6;padding:12px;"
             "overflow-x:auto;font-size:13px}h1{margin-bottom:0}.meta{color:#555}</style></head><body>",
             f"<h1>{html.escape(title)}</h1>",
             f"<p class='meta'>run {html.escape(stamp)} &middot; solver: {html.escape(result['status'])}, "
             f"{html.escape(result['message'])}, {result['time_ms']} ms</p>"]
    first = True
    breaks = rangebreaks(cfg)
    if timeline:
        for spec in timeline.get("figures", []):
            if spec["bars"]:
                parts.append(_gantt(spec, h2dt, breaks).to_html(full_html=False, include_plotlyjs=first))
                first = False
        if timeline.get("load"):
            parts.append(_load(timeline["load"]).to_html(full_html=False, include_plotlyjs=first))
            first = False
    parts.append("<h2>Plan</h2><pre>" + html.escape(report_text) + "</pre></body></html>")
    return "\n".join(parts)
