#!/usr/bin/env ruby
# test-project-review.rb [<workflows dir>] — pins project-review.yml: by hand on main only, the owner's app key in its
# last step only, no checkout, no `uses:`, no GITHUB_TOKEN permission; and runs each step's own text against a fake
# GitHub (a stand-in curl on PATH) with a real RSA key: the inputs' patterns, the head and base checks, a REAL-GAP that
# stands on its head, the two independent review seats, the JWT and installation token each used where they belong, and no token or key in the output.
# Exit 0 when every check passes.
require "yaml"
require "json"
require "open3"
require "tmpdir"
require "base64"
require "openssl"
dir = ARGV[0] || File.join(__dir__, "..", "workflows")
fails = 0
check = lambda do |ok, what|
  puts "#{ok ? "PASS" : "FAIL"} #{what}"
  fails += 1 unless ok
end
path = File.join(dir, "project-review.yml")
text = File.exist?(path) ? File.read(path) : ""
wf = File.exist?(path) ? YAML.safe_load(text, aliases: false) : {}
on = wf["on"] || wf[true] || {}                   # YAML 1.1 reads a bare `on:` key as true
inputs = on.dig("workflow_dispatch", "inputs") || {}
check.(on.is_a?(Hash) && on.keys == ["workflow_dispatch"], "by hand only (workflow_dispatch)")
check.(inputs.keys == %w[verified pr sha verdict reviewer report seat base base_sha] && inputs.values.all? { |i| i["required"] == true } &&
       inputs.dig("pr", "type") == "number" && inputs.dig("verdict", "type") == "choice" &&
       inputs.dig("verdict", "options") == %w[clear real-gap withdrawn-gap] &&
       inputs.dig("seat", "type") == "choice" && inputs.dig("seat", "options") == %w[A B legacy],
       "inputs: pr (a number), sha, verdict (clear, real-gap, withdrawn-gap), reviewer, report, seat and reviewed base branch and SHA; all required")
# GitHub does not enforce `type: number` on a REST dispatch (the proof, 2026-11-23: pr=abc queued a run named "pull
# request abc"), so the name takes the number only through a guard, tried live on a branch dispatch: a whole number
# from 1 to 999999 shows as its canonical digits (" 571" and "1e3" as 571 and 1000), anything else as "refused (not a
# number)" ("abc", "1.5", "-5", "0", "571 x", "1_000", "0b11", a newline), and "0x10" or "+5" never start the run. The
# verdict is a choice, which GitHub does enforce (422 for "foo bar" and "CLEAR").
PR_GUARD = "${{ inputs.pr >= 1 && inputs.pr <= 999999 && !contains(format('{0}', fromJSON(inputs.pr)), '.') && " \
           "format('{0}', fromJSON(inputs.pr)) || 'refused (not a number)' }}"
check.(wf["run-name"] == "project-review: pull request #{PR_GUARD}, ${{ inputs.verdict }} by ${{ inputs.seat }}",
       "the run's name carries the number (through the guard), the verdict and the reviewer's seat (both choices) only: no free text in the public list of runs")
check.(!wf["run-name"].to_s.sub(PR_GUARD, "").include?("inputs.pr"), "the run's name never shows the raw pull request value")
check.(wf["permissions"] == {} && (wf["jobs"] || {}).keys == ["project-review"], "no workflow-level permission, one job")
job = (wf["jobs"] || {})["project-review"] || {}
steps = job["steps"] || []
check.(job["permissions"] == {} && job["environment"] == "project-review" && !job.key?("if") &&
       steps.none? { |s| s.key?("if") || s.key?("continue-on-error") || s.key?("uses") } && !text.match?(/^\s*-?\s*uses:/),
       "the job: no token permission, environment project-review, no condition, no `uses:` (no checkout)")
check.(wf.dig("concurrency", "cancel-in-progress") == false && wf.dig("concurrency", "group") == "project-review-${{ inputs.sha }}",
       "one run at a time per head (the status belongs to the commit); a running one is never cancelled (a waiting one can be replaced: the reviewer waits for its run, then reads back)")
check.(steps.length == 3 && steps[0]["env"] == { "REF" => "${{ github.ref }}" } &&
       steps[0]["run"].to_s.strip == '[ "$REF" = refs/heads/main ] || { echo "::error::project-review runs on main only: fails closed"; exit 1; }',
       "the first step fails any ref but main")
last = steps.last || {}
check.(steps.select { |s| s.to_s.include?("secrets.") || s.to_s.include?("vars.") } == [last] && text.scan("secrets.").size == 1 &&
       last.dig("env", "APP_KEY") == "${{ secrets.PROJECT_REVIEW_APP_KEY }}" && last.dig("env", "APP_ID") == "${{ vars.PROJECT_REVIEW_APP_ID }}",
       "the app's key and id reach the last step only")
check.(!steps.empty? && steps.none? { |s| s["run"].to_s.include?("${{") }, "no ${{ }} in any run (values come through env)")
lrun = last["run"].to_s
check.(lrun.include?("curl -fsS --proto '=https' -X") && !lrun.match?(/curl[^\n]*(\s-L\b|--location)/) && lrun.include?("umask 077") &&
       lrun.index("unset APP_KEY").to_i > lrun.index('printf \'%s\\n\' "$APP_KEY" > "$key"').to_i && lrun.scan("$APP_KEY").size == 1,
       "curl: https only, no redirects followed; the key file under umask 077; the key leaves the environment once written")
check.(text.include?("waits for its own run") && text.include?("to complete, and only then reads the head's statuses back") &&
       text.include?("that is the answer, final for that head; do not dispatch again") &&
       text.include?("that run succeeded") && text.include?("name it in the report and do not loop") &&
       text.include?("naming its reviewer tag and report"),
       "the header tells the reviewer to wait for its run, then read back, to stop on a refusal or any other failure, and that a partial withdrawal's failure is a success")
check.(text.include?("a mismatch counts as no status"), "the header says a status that names another pull request or base counts as none")
check.(text.scan("${{ inputs.").size == text.scan(/^\s+(VERIFIED|PR|SHA|VERDICT|REVIEWER|REPORT|SEAT|BASE|BASE_SHA): \$\{\{ inputs\.\w+ \}\}$/).size + 4,
       "inputs appear only in env, the run's name and the concurrency group")

# --- the steps' own text, against a fake GitHub -------------------------------------------------------------------------
FAKE_CURL = <<~'SH'
  #!/usr/bin/env bash
  # a stand-in curl: answers from $FAKE/<name>.json, logs each call to $FAKE/calls; a missing answer fails like curl -f
  method=GET auth="" data="" url=""
  while [ $# -gt 0 ]; do
    case "$1" in
      -X) method=$2; shift 2 ;;
      -H) case "$2" in "Authorization: Bearer "*) auth=${2#Authorization: Bearer } ;; esac; shift 2 ;;
      --data) data=$2; shift 2 ;;
      --proto) shift 2 ;;
      -*) shift ;;
      *) url=$1; shift ;;
    esac
  done
  path=${url#https://api.example.invalid/}
  printf '%s\t%s\t%s\t%s\n' "$method" "$path" "$auth" "$data" >> "$FAKE/calls"
  case "$method $path" in
    "GET app") name=app ;;
    "GET repos/klexical/openRS_/installation") name=installation ;;
    "POST app/installations/77/access_tokens") name=token ;;
    "GET repos/klexical/openRS_/git/ref/heads/"*) name=tip; if [ -f "$FAKE/tip-read" ] && [ -f "$FAKE/late-tip.json" ]; then name=late-tip; fi; touch "$FAKE/tip-read" ;;
    "GET repos/klexical/openRS_/pulls/"*) name=pr; if [ -f "$FAKE/again" ] && [ -f "$FAKE/late.json" ]; then name=late; fi; touch "$FAKE/again" ;;
    "GET repos/klexical/openRS_/commits/"*"/statuses?per_page=100&page=1") name=statuses ;;
    "GET repos/klexical/openRS_/commits/"*"/statuses?per_page=100&page="*) name=statuses-p${path##*page=}
      [ -f "$FAKE/$name.json" ] || { echo '[]'; exit 0; } ;;
    "POST repos/klexical/openRS_/statuses/"*) name=posted ;;
    *) name=unknown ;;
  esac
  [ -f "$FAKE/$name.json" ] || { echo "curl: (22) The requested URL returned error: 404" >&2; exit 22; }
  if [ "$name" = posted ]; then
    jq --argjson requested "$data" '$requested + .' "$FAKE/$name.json"
  else
    cat "$FAKE/$name.json"
  fi
SH
SHA = "0123456789abcdef0123456789abcdef01234567"
TOKEN = "ghs_installation_token_for_the_test"
KEY = OpenSSL::PKey::RSA.new(2048)
BASE = "b" * 40
GOOD = { "VERIFIED"=>"true", "BASE" => "main", "BASE_SHA" => BASE, "OWNER" => "42", "ACTOR" => "42", "PR" => "473", "SHA" => SHA, "VERDICT" => "clear", "REVIEWER" => "a1b2c3d4e5f6", "REPORT" => "1" * 32, "SEAT" => "B", "GITHUB_RUN_ATTEMPT" => "1",
         "GITHUB_RUN_ID" => "4242", "GITHUB_SERVER_URL" => "https://github.com" }
RUN_URL = "https://github.com/klexical/openRS_/actions/runs/4242/attempts/1"
WHERE = "(PR 473 to main)"
KEY0 = "a1b2c3d4e5f6/#{"1" * 32}"
as_key = ->(k) { r, f = k.split("/", 2); { "REVIEWER" => r, "REPORT" => f } }

run_step = lambda do |step, env, answers = {}|
  Dir.mktmpdir do |d|
    bin = File.join(d, "bin"); fake = File.join(d, "fake"); tmp = File.join(d, "tmp")
    [bin, fake, tmp].each { |p| Dir.mkdir(p) }
    File.write(File.join(bin, "curl"), FAKE_CURL); File.chmod(0o755, File.join(bin, "curl"))
    answers = answers.map do |key, value|
      if key.start_with?("statuses") && value.is_a?(Array)
        page = key.split("-p")[1].to_i
        value = value.each_with_index.map { |item,i| { "id" => 5000 - page * 100 - i }.merge(item) }
      end
      [key,value]
    end.to_h
    { "app" => { "slug" => "openrs-project-review" }, "installation" => { "id" => 77 }, "token" => { "token" => TOKEN },
      "pr" => { "state" => "open", "base" => { "ref" => "main", "sha" => BASE }, "head" => { "sha" => SHA, "repo" => { "full_name" => "klexical/openRS_" } } },
      "tip" => { "ref" => "refs/heads/#{env['BASE']}", "object" => { "type" => "commit", "sha" => BASE } },
      "statuses" => [],
      "posted" => { "creator" => { "login" => "openrs-project-review[bot]" } } }.merge(answers).each { |k, v| File.write(File.join(fake, "#{k}.json"), JSON.generate(v)) unless v.nil? }
    base = { "PATH" => "#{bin}:#{ENV["PATH"]}", "FAKE" => fake, "RUNNER_TEMP" => tmp, "REPO" => "klexical/openRS_",
             "API" => "https://api.example.invalid", "APP_ID" => "12345", "APP_KEY" => KEY.to_pem }
    out, st = Open3.capture2e(base.merge(env), "bash", "-e", "-c", step["run"].to_s, chdir: d)
    calls = File.exist?(File.join(fake, "calls")) ? File.read(File.join(fake, "calls")).lines.map { |l| l.chomp.split("\t", 4) } : []
    [st.success?, out, calls, Dir.children(tmp)]
  end
end
posts = ->(calls) { calls.select { |c| c[0] == "POST" && c[1].start_with?("repos/klexical/openRS_/statuses/") } }

check.(steps[1]["env"].values_at("ACTOR","OWNER","VERIFIED") ==
       ["${{ github.actor_id }}","${{ github.repository_owner_id }}","${{ inputs.verified }}"] &&
       inputs.dig("verified","default") == false, "owner identity and explicit evidence confirmation")
%w[PR SHA VERDICT REVIEWER REPORT SEAT BASE BASE_SHA].each do |key|
  check.([steps[1],last].all? { |s| s.dig("env",key) == "${{ inputs.#{key.downcase} }}" }, "input wired through both steps: #{key}")
end
ok, = run_step.(steps[0] || {}, { "REF" => "refs/heads/main" })
check.(ok, "main only: refs/heads/main passes")
ok, = run_step.(steps[0] || {}, { "REF" => "refs/heads/feature/x" })
check.(!ok, "main only: another branch fails")

ok, = run_step.(steps[1] || {}, GOOD)
check.(ok, "inputs: a number, a full SHA, a verdict and a report name pass")
{ "unconfirmed evidence"=>{"VERIFIED"=>"false"}, "non-owner" => {"ACTOR"=>"43"}, "missing identity" => {"ACTOR"=>"", "OWNER"=>""},
  "legacy clear" => {"SEAT"=>"legacy"}, "legacy objection" => {"SEAT"=>"legacy","VERDICT"=>"real-gap"},
  "short base" => {"BASE_SHA"=>"abc"}, "unknown target" => {"BASE"=>"other"},
  "filename for new evidence" => {"REPORT"=>"a.md"}, "pr 0" => { "PR" => "0" }, "pr with a letter" => { "PR" => "47a" }, "an empty pr" => { "PR" => "" },
  "an upper-case SHA" => { "SHA" => SHA.upcase }, "a short SHA" => { "SHA" => SHA[0, 39] },
  "a report with a space" => { "REPORT" => "my report.md" }, "a report with a slash" => { "REPORT" => "../x.md" },
  "an upper-case report" => { "REPORT" => "Report.md" }, "a report of 45 characters" => { "REPORT" => "a" * 45 },
  "a short reviewer tag" => { "REVIEWER" => "a1b2c3d4e5f" }, "an upper-case reviewer tag" => { "REVIEWER" => "A1B2C3D4E5F6" },
  "no reviewer tag" => { "REVIEWER" => "" },
  "another verdict" => { "VERDICT" => "approve" }, "a re-run (attempt 2)" => { "GITHUB_RUN_ATTEMPT" => "2" },
  "no run attempt" => { "GITHUB_RUN_ATTEMPT" => "" }, "another seat" => { "SEAT" => "haiku" }, "no seat" => { "SEAT" => "" },
  "sonnet, which no longer reviews (Q232)" => { "SEAT" => "sonnet" },
  "fable, which no longer reviews (2026-12-03)" => { "SEAT" => "fable" }, "an opus-3 seat" => { "SEAT" => "opus-3" } }.each do |what, bad|
  ok, = run_step.(steps[1] || {}, GOOD.merge(bad))
  check.(!ok, "inputs: #{what} fails")
end

post = last
ok, out, calls, left = run_step.(post, GOOD)
p1 = posts.(calls)
body = p1.first ? JSON.parse(p1.first[3]) : {}
check.(ok && p1.size == 1 && p1.first[1] == "repos/klexical/openRS_/statuses/#{SHA}" &&
       body == { "state" => "pending", "context" => "project-review", "description" => "v2 C1 B #{KEY0} #{WHERE} #{BASE}",
                 "target_url" => RUN_URL },
       "the first seat's clear at the reviewed head: pending (1 of 2), context project-review, the evidence digest, the seat, the pull request and base, the run's attempt")
jwt_calls = calls.select { |c| ["GET app", "GET repos/klexical/openRS_/installation", "POST app/installations/77/access_tokens"].include?("#{c[0]} #{c[1]}") }
jwt = jwt_calls.first&.at(2).to_s
h, pl, sg = jwt.split(".")
b64 = ->(s) { Base64.urlsafe_decode64(s + "=" * ((4 - s.length % 4) % 4)) }
claims = pl ? JSON.parse(b64.(pl)) : {}
check.(jwt_calls.size == 3 && jwt_calls.all? { |c| c[2] == jwt } && sg &&
       KEY.public_key.verify("SHA256", b64.(sg), "#{h}.#{pl}") && JSON.parse(b64.(h)) == { "alg" => "RS256", "typ" => "JWT" } &&
       claims["iss"] == "12345" && claims["exp"] - claims["iat"] <= 600,
       "the app's JWT: RS256 signed with the key, issued by the app id, ten minutes at most")
tok = calls.find { |c| c[1] == "app/installations/77/access_tokens" }
check.(tok && JSON.parse(tok[3]) == { "repositories" => ["openRS_"], "permissions" => { "statuses" => "write", "pull_requests" => "read" } },
       "the installation token: this repository only, statuses write and pull requests read")
refs = calls.select { |c| c[1].start_with?("repos/klexical/openRS_/git/ref/") }
check.(refs.size == 2 && refs.all? { |c| c.take(3) == ["GET","repos/klexical/openRS_/git/ref/heads/main",""] },
       "both exact public branch reads use no credentials")
check.((calls - jwt_calls - refs).all? { |c| c[2] == TOKEN }, "remaining calls use the installation token, never the JWT")
shown = out.lines.reject { |l| l.start_with?("::add-mask::") }.join
check.(!shown.include?(TOKEN) && !shown.include?(jwt) && !out.include?("PRIVATE KEY") && left.empty?,
       "no token, JWT or key in the output, and the key file is gone")
check.(out.lines.count { |l| l.start_with?("::add-mask::") } == 2, "both the JWT and the installation token are masked")

ok, _, calls = run_step.(post, GOOD.merge("VERDICT" => "real-gap"))
check.(ok && posts.(calls).size == 1 && JSON.parse(posts.(calls).first[3])["state"] == "failure" &&
       JSON.parse(posts.(calls).first[3])["description"] == "v2 G B #{KEY0} #{WHERE} #{BASE}",
       "real-gap: failure, with the report's name")
BOT = { "login" => "openrs-project-review[bot]" }
mine = { "context" => "project-review", "state" => "failure", "creator" => BOT,
         "description" => "Review found a REAL-GAP: #{KEY0} #{WHERE}" }
cleared = { "context" => "project-review", "state" => "success", "creator" => BOT,
            "description" => "Review clear (REAL-GAP withdrawn): #{KEY0} #{WHERE}" }
# two reviewers' REAL-GAPs on one head (legacy history), newest first
gap = ->(r) { mine.merge("description" => "Review found a REAL-GAP: #{r} #{WHERE}") }
part = ->(r) { mine.merge("description" => "Review REAL-GAP withdrawn: #{r} #{WHERE}") }
A = "0000000000aa/review-a-fable.md"
B = "0000000000bb/review-b-opus.md"
other = { "context" => "Build & Test", "state" => "success", "creator" => { "login" => "github-actions[bot]" } }
ok, _, calls = run_step.(post, GOOD, { "statuses" => [mine] })
check.(!ok && posts.(calls).empty?, "clear on a head with this app's REAL-GAP: refused, nothing posted")
ok, _, calls = run_step.(post, GOOD, { "statuses" => [mine.merge("creator" => { "login" => "github-actions[bot]" })] })
check.(ok && posts.(calls).size == 1, "a failure posted by another source does not count as this app's REAL-GAP")
ok, _, calls = run_step.(post, GOOD.merge("SEAT"=>"legacy", "VERDICT" => "withdrawn-gap"), { "statuses" => [mine] })
check.(ok && posts.(calls).size == 1 && JSON.parse(posts.(calls).first[3]) ==
       { "state" => "pending", "context" => "project-review", "description" => "v2 W legacy #{KEY0} #{WHERE}",
         "target_url" => RUN_URL },
       "withdrawn-gap on a head with this app's (pre-Q231) REAL-GAP: pending, saying so (no model has cleared)")
ok, _, calls = run_step.(post, GOOD.merge("SEAT"=>"legacy", "VERDICT" => "withdrawn-gap"))
check.(!ok && posts.(calls).empty?, "withdrawn-gap with no REAL-GAP to withdraw: refused")
ok, _, calls = run_step.(post, GOOD.merge("SEAT"=>"legacy", "VERDICT" => "withdrawn-gap", "REPORT" => "review-report-473-sonnet.md"), { "statuses" => [mine] })
check.(!ok && posts.(calls).empty?, "withdrawn-gap naming another report than the standing REAL-GAP's: refused")
ok, _, calls = run_step.(post, GOOD.merge("SEAT"=>"legacy", "VERDICT" => "withdrawn-gap", "REVIEWER" => "ffffffffffff"), { "statuses" => [mine] })
check.(!ok && posts.(calls).empty?, "withdrawn-gap of the same report name by another reviewer tag: refused (a reviewer withdraws only its own)")
# two reviewers who name their reports alike: the tag keeps their gaps apart
same = "review.md"
ok, _, calls = run_step.(post, GOOD.merge("SEAT"=>"legacy", "VERDICT" => "withdrawn-gap", "REVIEWER" => "0000000000bb", "REPORT" => same),
                         { "statuses" => [gap.("0000000000bb/#{same}"), gap.("0000000000aa/#{same}")] })
check.(ok && posts.(calls).size == 1 && JSON.parse(posts.(calls).first[3])["state"] == "failure",
       "two reviewers' REAL-GAPs under one report name, one withdrawn: failure (the other still stands)")
ok, _, calls = run_step.(post, GOOD.merge("REVIEWER"=>"333333333333"),
                         { "statuses" => [part.("0000000000bb/#{same}"), gap.("0000000000bb/#{same}"), gap.("0000000000aa/#{same}")] })
check.(!ok && posts.(calls).empty?, "two reviewers' REAL-GAPs under one report name, one withdrawn, then a clear: refused")
ok, _, calls = run_step.(post, GOOD.merge("REVIEWER"=>"333333333333"), { "statuses" => [cleared, mine] })
check.(ok && posts.(calls).size == 1, "clear after a withdrawn REAL-GAP (the app's newest status is the withdrawal): posted")
ok, _, calls = run_step.(post, GOOD.merge("SEAT"=>"legacy", "VERDICT" => "withdrawn-gap"), { "statuses" => [cleared, mine] })
check.(!ok && posts.(calls).empty?, "withdrawn-gap after the REAL-GAP was withdrawn: refused (nothing stands)")
posted = ->(calls) { posts.(calls).first ? JSON.parse(posts.(calls).first[3]).values_at("state", "description") : [] }
ok, _, calls = run_step.(post, GOOD.merge(as_key.(B)).merge("SEAT"=>"legacy", "VERDICT" => "withdrawn-gap"), { "statuses" => [gap.(B), gap.(A)] })
check.(ok && posted.(calls) == ["failure", "v2 W legacy #{B} #{WHERE}"],
       "two REAL-GAPs (A, then B), B withdrawn: a failure that records the withdrawal (A still stands)")
ok, _, calls = run_step.(post, GOOD.merge(as_key.(A)).merge("SEAT"=>"legacy", "VERDICT" => "withdrawn-gap"), { "statuses" => [gap.(B), gap.(A)] })
check.(ok && posted.(calls) == ["failure", "v2 W legacy #{A} #{WHERE}"],
       "two REAL-GAPs (A, then B), A withdrawn: the same, whichever was posted first (B still stands)")
ok, _, calls = run_step.(post, GOOD.merge("REVIEWER"=>"333333333333"), { "statuses" => [part.(B), gap.(B), gap.(A)] })
check.(!ok && posts.(calls).empty?, "two REAL-GAPs, B withdrawn, then a third report's clear: refused (A stands)")
ok, _, calls = run_step.(post, GOOD.merge(as_key.(A)).merge("SEAT"=>"legacy", "VERDICT" => "withdrawn-gap"), { "statuses" => [part.(B), gap.(B), gap.(A)] })
check.(ok && posted.(calls) == ["pending", "v2 W legacy #{A} #{WHERE}"],
       "two REAL-GAPs, B withdrawn, then A withdrawn: none is left, pending (no model has cleared)")
ok, _, calls = run_step.(post, GOOD.merge(as_key.(B)).merge("SEAT"=>"legacy", "VERDICT" => "withdrawn-gap"), { "statuses" => [part.(B), gap.(B), gap.(A)] })
check.(!ok && posts.(calls).empty?, "a report withdrawn twice: refused (its REAL-GAP no longer stands)")
both_gone = [cleared.merge("description" => "Review clear (REAL-GAP withdrawn): #{A} #{WHERE}"), part.(B), gap.(B), gap.(A)]
ok, _, calls = run_step.(post, GOOD.merge("REVIEWER"=>"333333333333"), { "statuses" => both_gone })
check.(ok && posts.(calls).size == 1, "both REAL-GAPs withdrawn, then a clear: posted")
ok, _, calls = run_step.(post, GOOD.merge("REVIEWER"=>"333333333333"), { "statuses" => [gap.(A), cleared.merge("description" => "Review clear (REAL-GAP withdrawn): #{A} #{WHERE}"), gap.(A)] })
check.(!ok && posts.(calls).empty?, "a REAL-GAP posted again after its withdrawal stands again: a clear is refused")
ok, _, calls = run_step.(post, GOOD.merge("REVIEWER"=>"333333333333"), { "statuses" => [mine.merge("state" => "success", "description" => "Review clear: #{B} #{WHERE}"), gap.(A)] })
check.(!ok && posts.(calls).empty?, "a REAL-GAP under a newer clear of another report's still stands: a clear is refused")
ok, _, calls = run_step.(post, GOOD.merge("REVIEWER"=>"333333333333"), { "statuses" => [other] * 99 + [gap.(A)], "statuses-p2" => [] })
check.(!ok && posts.(calls).empty?, "a REAL-GAP among 99 other statuses on a short first page: refused")
older = [cleared.merge("state"=>"success","description"=>"Review clear (REAL-GAP withdrawn): #{A} #{WHERE}"), gap.(A)]
[false,true].each do |reopened|
  newest = [other] * 100
  newest[0] = gap.(A) if reopened
  ok, _, calls = run_step.(post, GOOD.merge("REVIEWER"=>"333333333333"), {"statuses"=>newest,"statuses-p2"=>older})
  check.(reopened ? (!ok && posts.(calls).empty?) : (ok && posted.(calls).first == "pending"),
         "valid historical withdrawal on page two, newer objection on page one = #{reopened}")
end
{ "a description the run cannot read" => mine.merge("description" => "something else"),
  "a REAL-GAP posted as success" => mine.merge("state" => "success"),
  "a clear posted as failure" => mine.merge("description" => "Review clear: #{A} #{WHERE}"),
  "a pending status of the app's" => mine.merge("state" => "pending") }.each do |what, odd|
  ok, _, calls = run_step.(post, GOOD.merge("REVIEWER"=>"333333333333"), { "statuses" => [odd] })
  check.(!ok && posts.(calls).empty?, "#{what}: fails closed, nothing posted")
end
ok, _, calls = run_step.(post, GOOD, { "statuses" => [other] * 100, "statuses-p2" => [mine] })
check.(!ok && posts.(calls).empty?, "a REAL-GAP on the second page of statuses still stands")
ok, _, calls = run_step.(post, GOOD, { "statuses" => [other] * 100 }.merge((2..10).map { |i| ["statuses-p#{i}", [other] * 100] }.to_h))
check.(!ok && posts.(calls).empty?, "more statuses than ten pages: fails closed")
pr = ->(state, base, head, from = "klexical/openRS_") { { "pr" => { "state" => state, "base" => { "ref" => base, "sha" => BASE }, "head" => { "sha" => head, "repo" => { "full_name" => from } } } } }
{ "the head has moved on" => pr.("open", "main", SHA.reverse), "the pull request is closed" => pr.("closed", "main", SHA),
  "the base is another branch" => pr.("open", "feature/x", SHA), "the pull request cannot be read" => { "pr" => nil },
  "the head is a fork's" => pr.("open", "main", SHA, "someone/openRS_"),
  "the app is not installed" => { "installation" => nil }, "the app gets no token" => { "token" => nil },
  "the statuses cannot be read" => { "statuses" => nil }, "the status cannot be posted" => { "posted" => nil } }.each do |what, answers|
  ok, _, calls = run_step.(post, GOOD, answers)
  check.(!ok && (answers.key?("posted") || posts.(calls).empty?), "#{what}: fails#{answers.key?("posted") ? "" : ", nothing posted"}")
end
ok, _, calls = run_step.(post, GOOD.merge("BASE"=>"staging"), pr.("open", "staging", SHA))
check.(ok && posts.(calls).size == 1, "a pull request to staging is posted")
ok, _, calls = run_step.(post, GOOD.merge("BASE"=>"scratch/project-review-proof"), pr.("open", "scratch/project-review-proof", SHA))
check.(ok && posts.(calls).size == 1, "a pull request to the owner's proof base is posted")
long = GOOD.merge("PR"=>"999999", "BASE"=>"scratch/project-review-proof")
ok, _, calls = run_step.(post, long, pr.("open", long["BASE"], SHA))
d = posted.(calls).last.to_s
check.(ok && d.length <= 140 && d.end_with?("(PR 999999 to scratch/project-review-proof) #{BASE}"), "longest scoped clearance fits (#{d.length})")

s2 = ->(state, desc) { mine.merge("state"=>state, "description"=>desc) }
OPU = "0000000000cc/review-473-opus.md"
a = GOOD.merge("SEAT"=>"A","REVIEWER"=>"0000000000cc","REPORT"=>"2"*32)
ak = "#{a['REVIEWER']}/#{a['REPORT']}"
first = s2.("pending","v2 C1 A #{ak} #{WHERE} #{BASE}")
second = s2.("pending","v2 C1 B #{KEY0} #{WHERE} #{BASE}")
objection = s2.("failure","v2 G A #{ak} #{WHERE} #{BASE}")
withdraw = s2.("pending","v2 W A #{ak} #{WHERE}")
trial = lambda do |label, input, history, expected, extra={}|
  ok, _, calls = run_step.(post,input,{"statuses"=>history}.merge(extra))
  check.(expected ? (ok && posts.(calls).length == 1 && posted.(calls).first == expected) : (!ok && posts.(calls).empty?),label)
end
trial.("independent seats clear", GOOD,[first],"success")
trial.("reverse order clears", a,[second],"success")
trial.("same seat twice stays pending", GOOD,[second],"pending")
trial.("different tags in same seat stay pending", GOOD,[first.merge("description"=>first["description"].sub("C1 A","C1 B"))],"pending")
trial.("same tag cannot switch", GOOD.merge("REVIEWER"=>a["REVIEWER"]),[first],nil)
trial.("same evidence cannot fill two seats", GOOD.merge("REPORT"=>a["REPORT"]),[first],nil)
trial.("legacy post after the switch requires investigation", GOOD,
       [s2.("pending","Review clear 1/2: 0000000000dd/review-473-other.md opus #{WHERE}"),first],nil)
trial.("spoofed clear ignored", GOOD,[first.merge("creator"=>other["creator"])],"pending")
trial.("different context ignored", GOOD,[first.merge("context"=>"ci")],"pending")
trial.("other PR clear ignored", GOOD,[first.merge("description"=>first["description"].sub("473","474"))],"pending")
trial.("other base branch ignored", GOOD,[first.merge("description"=>first["description"].sub("main","staging"))],"pending")
trial.("old base SHA ignored", GOOD,[first.merge("description"=>first["description"].sub(BASE,"d"*40))],"pending")
trial.("retargeted PR refused", GOOD,[],nil,pr.("open","staging",SHA))
trial.("stale base refused", GOOD.merge("BASE_SHA"=>"d"*40),[],nil)
tip = { "ref"=>"refs/heads/main", "object"=>{"type"=>"commit","sha"=>"d"*40} }
trial.("stale PR metadata cannot clear an old target", GOOD,[first],nil,{"tip"=>tip})
trial.("branch advances during history read", GOOD,[first],nil,{"late-tip"=>tip})
trial.("unavailable target fails closed", GOOD,[first],nil,{"tip"=>nil})
trial.("wrong ref fails closed", GOOD,[first],nil,{"tip"=>tip.merge("ref"=>"refs/heads/staging","object"=>{"type"=>"commit","sha"=>BASE})})
trial.("wrong object fails closed", GOOD,[first],nil,{"tip"=>tip.merge("object"=>{"type"=>"tag","sha"=>BASE})})
stale = pr.("open","main",SHA)
stale["pr"]["base"]["sha"] = "d"*40
trial.("current reviewed branch can clear despite older PR metadata", GOOD,[first],"success",stale)
# Objections follow the unchanged head, including after target movement.
gap_input = GOOD.merge("VERDICT"=>"real-gap")
expected_gap = ["failure","v2 G B #{KEY0} #{WHERE} #{BASE}"]
{
  "target already advanced"=>{"tip"=>tip},
  "target advances during replay"=>{"late-tip"=>tip},
  "public ref unavailable"=>{"tip"=>nil},
  "PR retargeted"=>pr.("open","staging",SHA),
  "PR retargeted during replay"=>{"late"=>pr.("open","feature/x",SHA)["pr"]}
}.each do |label, answers|
  ok, _, calls = run_step.(post,gap_input,answers)
  check.(ok && posts.(calls).size == 1 && posted.(calls) == expected_gap,
         "objection preserves reviewed scope when #{label}")
end
{
  "closed"=>pr.("closed","main",SHA),
  "foreign"=>pr.("open","main",SHA,"other/repo"),
  "changed head"=>pr.("open","main",SHA.reverse),
  "late head change"=>{"late"=>pr.("open","main",SHA.reverse)["pr"]},
  "late closure"=>{"late"=>pr.("closed","main",SHA)["pr"]}
}.each do |label, answers|
  trial.("objection refused for #{label}",gap_input,[],nil,answers)
end
fresh = GOOD.merge("BASE_SHA"=>"d"*40,"REVIEWER"=>"444444444444","REPORT"=>"6"*32)
new_first = first.merge("description"=>first["description"].sub(BASE,"d"*40))
trial.("new target can clear without objection",fresh,[new_first],"success",{"tip"=>tip})
trial.("recorded objection blocks a new target clearance",fresh,[s2.(*expected_gap),new_first],nil,{"tip"=>tip})
trial.("withdrawal still requires current target",GOOD.merge("VERDICT"=>"withdrawn-gap"),
       [s2.(*expected_gap)],nil,{"tip"=>tip})
trial.("head changed while reading history", GOOD,[first],nil,{"late"=>pr.("open","main",SHA.reverse)["pr"]})
trial.("base changed while reading history", GOOD,[first],nil,{"late"=>pr.("open","staging",SHA)["pr"]})
trial.("objection blocks", GOOD,[objection],nil)
trial.("old scope objection still blocks", GOOD,[objection.merge("description"=>objection["description"].sub("473","474"))],nil)
trial.("wrong seat cannot withdraw", a.merge("SEAT"=>"B","VERDICT"=>"withdrawn-gap"),[objection],nil)
trial.("withdrawal cannot approve", a.merge("VERDICT"=>"withdrawn-gap"),[objection,second],"pending")
trial.("withdrawal invalidates earlier evidence", GOOD,[withdraw,objection,second],nil)
trial.("withdrawal requires fresh votes", GOOD.merge("REPORT"=>"5"*32),[withdraw,objection,second],"pending")
trial.("fresh votes after withdrawal", GOOD.merge("REPORT"=>"5"*32),[first.merge("description"=>first["description"].sub("2"*32,"4"*32)),withdraw,objection,second],"success")
quorum = s2.("success",second["description"].sub("C1","C2"))
trial.("valid quorum replays", GOOD,[quorum,first],"success")
trial.("new objection after quorum blocks", a.merge("VERDICT"=>"real-gap","REPORT"=>"7"*32),[quorum,first],"failure")
trial.("inconsistent quorum fails closed", GOOD,[s2.("success",first["description"].sub("C1","C2"))],nil)
trial.("trailing junk fails closed", GOOD,[s2.("pending",first["description"]+" junk")],nil)
trial.("ambiguous ordering fails closed", GOOD,[first.merge("id"=>1),second.merge("id"=>1)],nil)
trial.("unreadable page fails closed", GOOD,[],nil,{"statuses"=>{}})
%w[opus opus-2 fable].each do |model|
  g = s2.("failure","Review found a REAL-GAP: #{OPU} #{model} #{WHERE}")
  trial.("#{model} clear is historical",GOOD,[s2.("pending","Review clear 1/2: #{OPU} #{model} #{WHERE}")],"pending")
  trial.("#{model} tag stays historical",a,[s2.("pending","Review clear 1/2: #{OPU} #{model} #{WHERE}")],nil)
  trial.("#{model} gap blocks",GOOD,[g],nil)
  trial.("#{model} exact legacy withdrawal",GOOD.merge(as_key.(OPU)).merge("SEAT"=>"legacy","VERDICT"=>"withdrawn-gap"),[g],"pending")
  trial.("#{model} historical withdrawal readable",GOOD,[s2.("success","REAL-GAP withdrawn 2/2: #{OPU} #{model} #{WHERE}"),g],"pending")
end
trial.("unknown historical seat fails closed",GOOD,[s2.("pending","Review clear 1/2: #{OPU} sonnet #{WHERE}")],nil)
{ "a 2/2 clear posted as pending" => s2.("pending", "Review clear 2/2: #{OPU} opus #{WHERE}"),
  "a 1/2 clear posted as success" => s2.("success", "Review clear 1/2: #{OPU} opus #{WHERE}"),
  "a 0/2 clear" => s2.("pending", "Review clear 0/2: #{OPU} opus #{WHERE}"),
  "a REAL-GAP with a count" => s2.("failure", "Review found a REAL-GAP 1/2: #{OPU} opus #{WHERE}"),
  "a pre-Q231 withdrawal kind with models" => s2.("failure", "Review REAL-GAP withdrawn: #{OPU} opus #{WHERE}"),
  "a counted clear with no models" => s2.("pending", "Review clear 1/2: #{OPU} #{WHERE}") }.each do |what, odd|
  ok, _, calls = run_step.(post, GOOD, { "statuses" => [odd] })
  check.(!ok && posts.(calls).empty?, "Q231: #{what}: fails closed, nothing posted")
end
%w[state context description target_url].each do |field|
  ok, out, calls = run_step.(post, GOOD, { "posted" => { "creator" => BOT, field => "unexpected" } })
  check.(!ok && posts.(calls).size == 1 && out.include?("status response"),
         "unexpected #{field} in the posted status stops the run")
end
{ "another login" => { "creator" => { "login" => "someone-else[bot]" } }, "no creator" => {} }.each do |what, made|
  ok, out, calls = run_step.(post, GOOD, { "posted" => made })
  check.(!ok && posts.(calls).size == 1 && out.include?("fix the creator filter"),
         "the app's post comes back from #{what}: the run fails loudly after the post (its history would read nothing)")
end
ok, _, calls = run_step.(post, GOOD.merge("APP_ID" => ""))
check.(!ok && calls.empty?, "no app id: fails before any call")
ok, _, calls = run_step.(post, GOOD.merge("APP_KEY" => ""))
check.(!ok && calls.empty?, "no key: fails before any call")
ok, _, calls, left = run_step.(post, GOOD.merge("APP_KEY" => "not a key"))
check.(!ok && calls.empty? && left.empty?, "a key that cannot sign: fails before any call, and the key file is gone")

puts "project-review checks: #{fails.zero? ? "all passed" : "#{fails} failed"}"
exit(fails.zero? ? 0 : 1)
