# k6 browser containment: reproduced root cause

Date: 2026-12-01. Scope: authorized local-only diagnosis of BROWSER_NETWORK_CONTAINMENT_UNVERIFIED. No sandbox/application requests, production flags, package/runtime upgrades, new ports, commit or push.

## Reproduction

Command: `node --test tests/load/test/browser-containment.test.mjs`.

Observed: 1/1 characterization test passed on installed k6/Chromium. PASS means the limitation was reproduced, NOT that containment works.

- Fixture listens only on 127.0.0.1:18090.
- Main page origin: http://127.0.0.1:18090.
- Disallowed origin/sink: http://localhost:18090, same local server.
- Every main page registers page.route before page.goto; its route handler aborts any URL outside the allowed origin.
- An allowed document opens a popup. Sink received localhost:18090/popup-leak.
- An allowed document registers a service worker, then messages it. Worker fetches the disallowed sink; sink received localhost:18090/worker-leak.
- Real runtime reports typeof context.route === 'undefined'.

Only synthetic local URLs and no credentials/test card data are used. Temporary browser context is closed and the fixture is removed. The characterization belongs in the serial suite because it shares fixed port 18090 with other fixtures.

## Root cause

Pinned k6 1.7.1 exposes routing on Page, not BrowserContext. A route installed on an existing page does not cover the initial request of a new popup or independent service worker networking. Registering another route after a popup event is too late to protect its first request. Page request observers are post-send evidence, not a security boundary.

Source checked:
- https://github.com/grafana/k6/blob/v1.7.1/internal/js/modules/k6/browser/browser/browser_context_mapping.go — context methods expose newPage/addInitScript etc., not route or serviceWorkers.
- https://github.com/grafana/k6/blob/v1.7.1/internal/js/modules/k6/browser/common/browser_context.go — init-script handling is document script setup, not context-wide network interception.

## Fix boundary

Do NOT remove the production gate based on this test. Do not widen origin policy, disable browser security, fabricate UI proof or override window.open/serviceWorker in page JavaScript and call that network containment.

A working fix requires a revised, explicitly approved runtime/interception design: context-level pre-request interception including first popup navigation and a supported service-worker blocking policy (or equivalent lower-level isolation). Merely upgrading k6 without verifying those exact capabilities is not a fix. Current constraints pin k6 1.7.1 and disallow dependency/runtime changes, additional engines/control ports, and infrastructure changes; none were changed during diagnosis.

Pending user decision: allow an expanded runtime/interception design while retaining API-first flows, exact sandbox/Return policy, existing ports, secret hygiene and local-only verification. Until then, production remains BLOCKED. No claim that the requested operational unblock has been completed.
