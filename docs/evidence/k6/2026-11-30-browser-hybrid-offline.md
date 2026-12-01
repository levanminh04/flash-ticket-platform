# API-first browser hybrid — offline implementation evidence

Plan: [2026-11-30-k6-browser-hybrid-plan](../../superpowers/plans/2026-11-30-k6-browser-hybrid-plan.md). Implementation began 2026-11-30; final verification continued 2026-12-01.

## Scope

Only `tests/load/**`, browser K6 keys/comments in `.env.example` and k6 documentation/ledger. No application/provider sandbox or production requests, application seed/smoke/campaign/cleanup, real `.env` edits, service/Java/frontend/Kubernetes changes, deployment, commit or push. Pre-existing unrelated checkout changes were left alone.

## Implemented

- Explicit `full-flow-browser` / `full-flow-browser-v1`; API/PKCE login outside measurement, API order/payment, provider-only Chromium, API order/payment/ticket evidence. HTTP full-flow keeps its existing protocol block.
- Independent browser rate/VU budget; two k6 engines on 6565/6566; local fixture on 18090. Conflicting ports fail instead of being changed.
- Request interception before navigation, exact sandbox/backend Return policy, private provider input, sanitized lifecycle and metric lanes. UI/Return is never completion.
- Timestamped payment attempt identity/amount for crash recovery; protected payment orders never auto-cancelled, purchased seats consumed, ambiguous mutation never replayed.
- Windows Chromium stop proof through a private random TMPDIR/user-data-dir prefix; read-only process check repeated on recovery. No killing user Chrome by name or port; unknown/live evidence blocks cleanup.
- Separate browser journey/UI counters and latency, booking API latency/error samples, report cohorts/windows/duplicates including payment attempt identity. Final engine summaries provide explicit sanitized drop evidence; missing summary or nonzero drops aborts browser measurement.
- Browser calibration exercises real Chromium plus local dynamic API/form/ticket evidence, representative journaling and host/output guards. Identity binds fixture/config/version/browser rate/VU/path/UI contract bytes. Local proof expires after 24h and cannot certify provider/TLS/Internet capacity.
- Browser smoke has exactly 3 shared iterations per engine, 1 VU/BUYER, maxDuration 180s, gracefulStop 60s and no throughput target. Actual smoke integration verifies 3 API-confirmed completions and one buyer.
- Offline plan, readiness blockers, profile-aware CLI/recovery/seed selection, README and blank env template.

## Verification

- Task 4 targeted integration/regressions: 52/52 passed, no skips.
- Task 5 targeted model/options/calibration/doctor/CLI/report/browser tests: 47/47 passed, no skips.
- Fresh actual k6/Chromium smoke: all three journeys completed with exactly one buyer, both engines stopped.
- Full suite before final drop-evidence change: `npm --prefix tests/load test` → 136/136 passed, 0 skipped.
- Final reviewed full suite: `npm --prefix tests/load test` → **138/138 passed, 0 failed, 0 skipped**, exit 0 (2026-12-01); includes actual k6/Chromium loopback integration. Final output: `final-complete.tap` in the plan workspace. This verifies offline implementation, not provider or production readiness.
- Scoped `git diff --check` passed. Source/config/docs are uncommitted; ignored implementation ledger and TAP evidence remain in the plan workspace rather than being deleted without Git history.
- A concurrent local recheck encountered EADDRINUSE while the full suite owned 18090. It was rerun sequentially; no port was changed and no foreign process was stopped.

## Final self-review and rulings

Author self-review only: no Agent tool/fresh reviewer was available. Checked all five plan Review Focus categories, source/interface alignment, secrets, recovery/payment protection, process ownership and report semantics. This is weaker than independent review.

1. One-intent short local fixture uses 1s ramp + 1s hold rather than a schedule offering two iterations or a boundary-only ramp offering zero. Cost: scheduler variation can still make tiny fixtures fragile; campaign timings unchanged.
2. Browser exit proof uses pinned k6 TMPDIR/user-data-dir prefix, not browser process name/PID alone. Cost: future k6 launch changes require new capability verification; query failure/unsupported OS blocks.
3. Calibration test checks `verified` against actual rates/drops/host/stop evidence, not unconditional success. Cost: passing harness tests is not proof the configured generator capacity passed. A browser calibration observed drops and correctly stayed unverified; no automatic rate/VU adjustment.
4. Output-size traversal ignores only concurrent ENOENT from Chromium deleting temporary files. Cost: sampled size is not an enforced filesystem quota and may miss transient peaks; permission/symlink failures remain errors.
5. Production browser stays blocked by `BROWSER_NETWORK_CONTAINMENT_UNVERIFIED`, even with selector proof. `page.route` has no verified first-popup/service-worker request coverage on pinned k6. Cost: no sandbox pilot until containment capability is separately proven. This is the plan's fail-closed branch, not a claim all network paths were verified.

Review fixes: duplicate payment-attempt completions deduplicated; finite timestamp/payment identity retained; recovery rejects orderId/attemptId/amount changing within a journey; doctor uses configured app origin when checking UI proof; missing/nonzero final drop evidence cannot become a clean browser run. Each new regression was observed RED then GREEN. No deferred cosmetic changes were added.

## Runtime blockers — not performed

Production/browser pilot is **BLOCKED**. No verified full-network containment, real VNPay selector/redirect/popup proof, approved provider pilot, email route/fixture/runtime readiness or Internet capacity is claimed. Existing local form/proof must not be renamed into sandbox proof. Architecture readiness and a separate runtime assignment remain necessary; this evidence does not authorize transactions or provider load.

## Pinned references

- [Grafana hybrid approach](https://grafana.com/docs/k6/latest/using-k6-browser/recommended-practices/hybrid-approach-to-performance/): protocol/browser separation, not payment throughput authorization.
- [page.route](https://grafana.com/docs/k6/latest/javascript-api/k6-browser/page/route/): interception registration before navigation; not proof of popup/service-worker coverage.
- [k6 v1.7.1 browser_type.go](https://github.com/grafana/k6/blob/v1.7.1/internal/js/modules/k6/browser/chromium/browser_type.go): TMPDIR and user-data-dir creation used by process ownership proof.
