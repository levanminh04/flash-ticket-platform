# Browser hybrid — author review, 2026-12-01

Scope: API-first browser hybrid plan dated 2026-11-30. This is author self-review, not an independent security review or provider certification.

## Review Focus disposition

| Category | Evidence / disposition |
| --- | --- |
| Redirect/subresource/form/popup boundaries | Exact-origin request policy and route-before-navigation covered locally. First-popup/service-worker containment is not proven; production seed/prepare/run blocked with BROWSER_NETWORK_CONTAINMENT_UNVERIFIED. |
| Return-only versus completion | Shared API validator requires matching completed order/payment/tickets. UI finish is milestone only; report tests do not count it. |
| Crash/payment/Chromium ownership | Payment lifecycle records retain amount/attempt without URL. Recovery rejects changed identity or truncated/conflicting journal. Payment-started orders protected from cancel. Random private TMPDIR marker checked after k6 exit and again before recovery. |
| Metrics/window/cohort/duplicates | Browser/API lanes separate; late completion and start cohorts separate. Duplicate order/seat/attempt cannot inflate completions. Both engine final drop summaries required by browser runner. |
| Stale identity and sensitive output | Calibration binds fixture/config/runtime/browser budget/path/contract bytes, expires 24h; local scope cannot become provider proof. Lifecycle allowlist and recursive redaction protect provider input/URL fields. |

## Review findings fixed

- Timestamp missing from payment_confirmed made valid lifecycle fail parser; fixed at emitter, parser kept strict.
- Browser entrypoint lacked distinct journey counter names, lifecycle lane/amount and booking API latency/error samples; integrated and tested with real local k6.
- k6-only stopped status could overwrite stronger browser-stop result; raw result now retains worker/browser proof and recovery checks marker independently.
- runMeasured referenced undefined c.workload; uses config.workload and covers browser booking API outcome.
- Changing selector contract bytes did not invalidate proof; identity now hashes current bytes.
- Two different orders could reuse a payment attempt in report; completion deduplicates attempts too.
- Missing drop stream points could look like zero; sanitized per-worker final summary evidence now required.
- Doctor omitted configured app origin during UI proof validation; reuses validated root configuration.
- Recovery could overwrite order/attempt/amount identity; conflicting later identity now fails closed.

Regression tests were observed failing before fixes and then passing. See [offline implementation evidence](2026-11-30-browser-hybrid-offline.md) for aggregate verification and rulings.

## Boundaries

No live application/provider pilot, production campaign, environment flag changes, deploy, commit or push. No claims about Internet generator capacity, provider authorization, popup/service-worker containment or full production readiness. No unrelated frontend/service changes were made by this task. No deferred cosmetic findings.
