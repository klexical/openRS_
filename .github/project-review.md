# Independent project review

Two fresh sessions review the entire change independently. Either may use OpenCode.
Record the actual provider and model privately. Both sessions may use the same model.
Neither may have written the change, read the other assessment or inherited a writing
session. Start each from the same clean brief, exact diff and base context. Verify
the child session identities and reports before sharing findings. An incomplete
review earns no clearance. A concrete blocking finding is a REAL-GAP.

## Private record

Keep the patch, scope, reports, original transcripts, run links and full hashes
outside the public checkout. Obtain the number, target branch and head SHA
from the open, same-repository PR. Resolve the reviewed base SHA directly from
the target branch ref. GitHub can retain an older base SHA on an open PR. Supply
both reviewers with the current base context. Save the exact patch both saw
(for example, git diff --binary BASE...HEAD redirected to a file). Hash those
bytes with SHA-256. Verify the commit range and all changed files independently.

Use the following JSON shapes. Replace every example value. List every writing
session in authors. Use stable, consistently qualified session identifiers.
The scope inside each report repeats all top-level scope fields except authors.

```json
{"repository":"klexical/openRS_","pr":1,"base":"staging","base_sha":"FULL_BASE","sha":"FULL_HEAD","diff_sha256":"FULL_DIGEST","authors":["provider:writer-session-id"]}
```

```json
{"scope":{"repository":"klexical/openRS_","pr":1,"base":"staging","base_sha":"FULL_BASE","sha":"FULL_HEAD","diff_sha256":"FULL_DIGEST"},"seat":"A","provider":"ACTUAL_PROVIDER","model":"ACTUAL_MODEL","session":"provider:review-session-id","independent":true,"verdict":"clear","report":"Include paths, findings, evidence, limitations and what remains untested. Record the actual verdict."}
```

Run the trusted copy of the offline helper. Supply both records for clearance.
A single blocking report can be processed immediately. Preserve every objection.

```sh
python3 -I .github/scripts/review_evidence.py scope.json reviewed.patch A.json B.json
```

The helper prints candidate fields and the full evidence digest. It checks consistency.
It cannot authenticate sessions, detect paraphrases, verify Git history or post anything.
The reviewer tag uses the first 12 hex characters of SHA-256 over the case-folded
session identifier. The report uses the first 32 of SHA-256 over canonical JSON as
encoded by the helper. Keep the originals. Never publish private report text or keys.

## Owner publication and merge checks

1. Check each record against the actual author and reviewer sessions, the live PR,
   the full diff and unresolved findings. If uncertain, stop. Only the personal
   repository owner's account may dispatch. Anyone acting with that account could
   assert the same facts. Keep its credentials away from agents. An organization
   transfer needs a fresh publisher policy.
2. On main, dispatch project-review manually with one record at a time. Tick verified
   only after checking the evidence. The workflow sees tags and the owner assertion.
   It cannot verify the private records. Keep the existing environment restricted to
   main and the required status source restricted to the existing App.
3. Wait for each run and read back its exact App status and run URL before the next.
   A queued run can be replaced. A failed or missing post can leave an earlier green
   visible. Stop on any mismatch or missing report. Never auto-merge on green alone.
4. Read v2 entries as code, seat, reviewer/report, PR and branch. C1 means one seat
   pending. C2 means both clear. G blocks the entire head and invalidates earlier
   clearances. For G, submit the original reviewed branch and SHA even if the
   target advanced or the PR was retargeted. G can only post failure. Both PR
   checks still require the same open PR from this repository at the reviewed
   head. If that head changed or publication fails, preserve the finding privately,
   suspend merges and carry it into the next review. Never relabel its evidence.
   C1, C2 and G name the full reviewed base SHA. The head
   is the commit carrying the status. Historical clears cannot fill a seat.
5. Fix a real objection on a new head. For a documented mistaken objection, verify
   the original reviewer confirmed the withdrawal and keep their rationale privately. Use withdrawn-gap with
   the exact original tag, report and seat (legacy for pre-v2 records), and current
   PR coordinates. W records only removal of that objection. Other objections still
   fail the check. The last withdrawal leaves it pending. Obtain fresh evidence.
6. Immediately before merging, verify the latest required App status is C2 for this
   exact PR, base branch, base SHA and head. Check both records and the other required
   checks again. Read the target branch ref directly here too. A status belongs
   to a commit. Retargeting, reuse, base movement or
   a change racing the final API check can leave stale green visible. Re-review if
   anything moved. Never accept a legacy green as v2 evidence.

## Transition

1. Obtain two genuine independent Opus reviews of each migration PR under the
   existing rule. Resolve objections and verify the old App status for each head.
   Merge the staging companion first. The trusted workflow on main publishes
   statuses. Merge main last to activate the change.
2. Before activation, pause other merges and old dispatches, drain queued and
   running publishers and inventory outstanding objections privately. Retire
   old callers and update private reviewer instructions and status readers.
   Carry every unresolved finding forward for review, including across new heads.
   A historical post following a v2 record on a head stops further v2 posts there.
3. Exercise pending, blocking, documented withdrawal and two independent clears
   on a disposable proof PR with real evidence before resuming ordinary merges.
   Advance its target. Confirm a stale clearance fails and an objection still
   posts failure with its original scope. Verify that it blocks new clearances.
   Clears and withdrawals use two public ref reads against anonymous API quota.
   Stop if either fails.
   Verify the required App source and read back the latest status separately,
   even when the publisher accepted the POST response. Recheck open PRs.
4. If a problem appears, suspend dispatch and merges. Preserve history and fix
   forward. The old parser cannot interpret v2 records on existing heads.
