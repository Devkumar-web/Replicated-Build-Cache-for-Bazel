"""Render a self-contained presentation from a completed live demonstration."""
import base64
import csv
from html import escape
import json
from pathlib import Path
from statistics import median

ROOT = Path(__file__).resolve().parent


def render(directory):
    events=json.loads((directory/"events.json").read_text())
    image=base64.b64encode((ROOT/"docs/architecture.png").read_bytes()).decode()
    tested=[]
    for event in events:
        facts=[]
        for key,val in event.items():
            if key!="event":
                facts.append(f"<dt>{escape(key.replace('_',' '))}</dt><dd>{escape(str(val))}</dd>")
        tested.append(f"<li><strong>{escape(event['event'])}</strong><dl>{''.join(facts)}</dl></li>")
    with (ROOT/"evidence/re2/results.csv").open() as f:
        samples=list(csv.DictReader(f))
    chart = base64.b64encode((ROOT/"evidence/re2/build-times.png").read_bytes()).decode()
    table=[]
    for name in ("local","bazel-remote","java"):
        for stage in ("cold","unchanged","one-source","shared-header","node-outage"):
            rows=[r for r in samples if r["backend"]==name and r["scenario"]==stage]
            if rows:
                secs=median(float(r["seconds"]) for r in rows)
                hits=sum(int(r["compile_hits"]) for r in rows)
                requests=sum(int(r["compile_actions"]) for r in rows)
                table.append(f"<tr><th>{name}</th><td>{stage}</td><td>{secs:.2f} s</td><td>{hits} / {requests}</td></tr>")
    html=f"""<!doctype html><html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Replicated build cache · demonstration</title><style>
body{{font:16px/1.55 system-ui,sans-serif;max-width:64rem;margin:3rem auto;padding:0 1.3rem;color:#173746}}
h1,h2{{line-height:1.15}}h2{{margin-top:2.2rem}}img{{max-width:100%;height:auto}}li{{margin:.8rem 0}}
dl{{display:flex;gap:.35rem;flex-wrap:wrap;font-size:.87rem}}dt{{color:#475d65}}dd{{margin:0 .9rem 0 0;overflow-wrap:anywhere}}
table{{border-collapse:collapse;width:100%;font-variant-numeric:tabular-nums}}td,th{{padding:.4rem;text-align:left;border-bottom:1px solid #becdd2}}
</style><main><h1>Replicated build cache</h1><p>Bazel workers share compiled outputs through a Java gateway. SQLite tracks references and each artifact has two storage replicas.</p>
<img alt="One gateway with SQLite, replica placement and maintenance connected to three storage nodes" src="data:image/png;base64,{image}">
<h2>Live recovery checks</h2><p>Each entry below passed in this demonstration.</p><ol>{''.join(tested)}</ol>
<h2>Recorded RE2 benchmark</h2><p>Single-host measurements from independent clean Bazel workers. Times are medians for each condition. Compile hits are summed across the trials.</p>
<img alt="RE2 build time medians and separate trials" src="data:image/png;base64,{chart}">
<table><thead><tr><th>Backend</th><th>Build</th><th>Wall time</th><th>Compile hits</th></tr></thead><tbody>{''.join(table)}</tbody></table>
</main></html>"""
    report=directory/"report.html"
    report.write_text(html)
    return report
