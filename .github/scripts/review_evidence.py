"""Offline owner preflight. Prints candidate inputs only. Never contacts GitHub."""
import argparse
import hashlib
import json
import re
from pathlib import Path

def require(ok, message):
    if not ok:
        raise ValueError(message)

def digest(data):
    return hashlib.sha256(data).hexdigest()

def unique(items):
    result = dict(items)
    require(len(result) == len(items), "Duplicate JSON field")
    return result

def identity(value):
    require(isinstance(value, str) and 4 <= len(value) <= 180
            and re.fullmatch(r"[A-Za-z0-9_.-]+:[A-Za-z0-9_./-][A-Za-z0-9_.:/-]*", value)
            and value.partition(":")[2].casefold() not in {"unknown","none","n/a"},
            "Use stable, provider-qualified session identifiers")
    return value.casefold()

def check(scope, patch, records):
    require(set(scope) == {"repository","pr","base","base_sha","sha","diff_sha256","authors"},
            "Unexpected scope fields")
    require(scope["repository"] == "klexical/openRS_" and type(scope["pr"]) is int
            and 1 <= scope["pr"] <= 999999, "Wrong repository or PR")
    require(scope["base"] in ("main","staging","scratch/project-review-proof")
            and all(re.fullmatch("[a-f0-9]{40}", scope[k]) for k in ("sha","base_sha")),
            "Invalid branch or commits")
    require(patch.startswith(b"diff --git ") and digest(patch) == scope["diff_sha256"],
            "Missing or different reviewed patch")
    require(isinstance(scope["authors"], list) and scope["authors"], "Identify every writing session")
    sessions = {identity(v) for v in scope["authors"]}
    reviewed = {k:v for k,v in scope.items() if k != "authors"}
    require(1 <= len(records) <= 2, "Supply both reviews or a blocking finding")
    findings, seats, tags, output = set(), set(), set(), []
    for row in records:
        require(set(row) == {"scope","seat","provider","model","session","independent","verdict","report"}
                and row["scope"] == reviewed and type(row["scope"]["pr"]) is int,
                "Incomplete record or mismatched review scope")
        require(all(isinstance(row[k],str) and row[k].strip() and row[k].strip().lower()
                    not in ("unknown","unspecified","n/a","unverified","tbd") for k in ("provider","model")),
                "Verify the provider and model")
        sid = identity(row["session"])
        tag = digest(sid.encode())[:12]
        seat = row["seat"]
        require(row["independent"] is True and sid not in sessions and tag not in tags,
                "Check author separation, session identity and independence")
        require(seat in ("A","B") and seat not in seats, "Two distinct seats required")
        require(row["verdict"] in ("clear","real-gap"), "Unresolved or incomplete review")
        require(isinstance(row["report"],str), "Include the report")
        text = " ".join(row["report"].casefold().split())
        require(len(text) >= 80 and text not in findings, "Missing, short or duplicate report")
        findings.add(text)
        sessions.add(sid)
        seats.add(seat)
        tags.add(tag)
        full = digest(json.dumps(row, sort_keys=True, separators=(",",":"), allow_nan=False).encode())
        inputs = {k:scope[k] for k in ("pr","base","base_sha","sha")}
        inputs.update(seat=seat, reviewer=tag, report=full[:32], verdict=row["verdict"])
        output.append(dict(evidence_sha256=full, candidate_inputs=inputs))
    gaps = [x for x in output if x["candidate_inputs"]["verdict"] == "real-gap"]
    require(gaps or len(output) == 2, "A single clear is insufficient")
    return gaps or output

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("scope", type=Path)
    parser.add_argument("patch", type=Path)
    parser.add_argument("reports", nargs="+", type=Path)
    args = parser.parse_args()
    def load(path):
        return json.loads(path.read_text(encoding="utf8"), object_pairs_hook=unique)
    try:
        result = check(load(args.scope), args.patch.read_bytes(), [load(p) for p in args.reports])
    except (OSError, TypeError, KeyError, ValueError) as exc:
        parser.error(str(exc))
    print(json.dumps(result, indent=2))
