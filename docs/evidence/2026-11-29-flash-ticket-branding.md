# Flash Ticket branding — execution ledger

- Date: 2026-11-29.
- Spec: `docs/superpowers/specs/2026-11-29-flash-ticket-branding-design.md`.
- Plan: `docs/superpowers/plans/2026-11-29-flash-ticket-branding-plan.md`.
- User approvals: “Duyệt thiết kế”, “Duyệt Native”, then **“Duyệt deploy prod”** with explicit acceptance of brief Keycloak restart interruption. Existing checkout `dev/son`; no Git push/commit or provider public publishing authorized. Production deployment is restricted to frontend branding and Keycloak theme, no Secret/credential changes.
- Status: **PRODUCTION BRANDING DEPLOYED; FRONTEND/KEYCLOAK READY; GOOGLE/FACEBOOK POST-DEPLOY E2E PASS**. Historical pre-deploy limits below are superseded only where the production acceptance section explicitly verifies them. Google/Meta logo persistence verified; fresh authorized-account OAuth checks PASS. Limits and failed checks below remain explicit.

## Rulings / pre-flight

- Ruling: use this task-owned evidence file as ledger in the existing checkout, not a worktree/commit-based SDD workspace — user chose inline and did not request a worktree; no commits allowed — cost: uncommitted work shares checkout, so modify only task paths and preserve all unrelated changes.
- Pre-flight T1→T2: canonical mark/favicon must be byte-identical to theme and ConfigMap payloads; contract tests will cover resource and mount paths.
- Pre-flight T1→T3: provider upload consumes 1024/120 PNGs, not exploratory mockup; exact upload constraints checked before submit.
- Pre-flight T1/T2/T3→T4: distinguish frontend preview/source, Keycloak source package and provider live state; no production deployment inferred.
- Ruling: do not create new sessions/review workers — tasks depend on shared assets/browser state and user chose Native; no subagent tool available — cost: final review is self-review, not independent.
- Ruling: also remove Navbar.css's existing brightness(0) filter from the brand image — otherwise the correct new two-color asset renders solid black — cost: one additional scoped CSS line changes; verify computed filter/color asset in Chrome.
- Ruling: restore node_modules via npm ci using the unchanged lockfile after confirming the Phosphor package is declared/locked but absent locally — no new dependency/version — cost: local dependency install is refreshed; package-lock remains unchanged.
- Design tokens: gold #cc9900, charcoal #1d1e22, ink #805c00, white, soft gold #fff4cc. Keep Inter/system and one-column inherited login form. Boldness is concentrated in the cat-ticket mark; no extra animation/marketing copy.
- No exploratory image/mockup was generated. Production assets are deterministic original vector/raster geometry, not a screenshot or image traced from stock. Provider uploads use generated PNG exports only.

## Task 1 — assets / frontend

- RED: frontend contract test failed on missing brand assets, Vite icon ref and stock-navbar ref (assertions, not dependency failures).
- GREEN: exported 7 assets; all 4 frontend contract tests passed.
- Initial frontend build FAIL: TS2307, existing locked `@phosphor-icons/react` missing from node_modules. Restored existing lockfile packages with npm ci --ignore-scripts; background command exited 0 including frontend build. No package/dependency declaration changed.

## Task 2 — Keycloak theme / packaging

- RED: full contracts detected source/ConfigMap CSS + properties drift and missing image mounts/resources.
- GREEN: copied canonical SVG/ICO to theme, synchronized all text/binary payloads and added explicit mount items. All 6 frontend/theme contracts PASS, scoped diff whitespace PASS.
- Keycloak CSS inherits forms unchanged, adds decorative header mark, retains text name/focus/error behavior and 48px social controls. No FTL override, live deployment or restart.

## Task 3 — provider branding

- Google: correct project checked; no previous app logo present. Official uploader accepts square PNG/JPG/BMP, recommends 120px, <1 MB; uploaded 120 PNG. Save returned “Branding changes saved!”. Reload confirmed Current App logo 120×120 loaded; Testing means verification not required now. No publish/review/credential changes.
- Meta: correct app checked; App icon uploader initially empty. Official picker used a detached input; temporarily attached that same input for Chrome upload tool, retaining its native change handlers, then restored prototype immediately. Uploaded original 1024 PNG, applied official crop and requested Save. Meta returned settings saved but app icon NOT saved: white background rejected, transparent background requested.
- Task 3 Ruling: change only Meta 1024 export to transparent RGBA, contrary to the plan's opaque assumption — official live uploader rejects white; preserve geometry/Google export — cost: Meta image has transparent margins, verified with alpha contract and real upload. No permission/publishing bypass.
- Meta second upload: transparent PNG passed; no save error, then reload showed exact filename `flash-ticket-app-1024.png` with a loaded 168×168 icon thumbnail. Correct app ID reconfirmed; temporary upload/redaction helpers absent after reload. Meta logo persisted PASS; consent-screen display checked separately.
- Credential/contact elements excluded from accessibility snapshots; no client-secret value read. Temporary redaction/file-input instrumentation is not product UI implementation and is removed/reloaded after upload.

## Task 4 — verification / review

- Frontend preview: original Chrome tab, 1440×900 and 390×844, logo loaded, computed filter=none, no horizontal overflow. Favicon SVG/ICO/PNG and app PNG returned HTTP 200 with expected MIME. Viewport emulation reset. Screenshots contain unauthenticated local UI only.
- Local backend data NOT AVAILABLE: existing env points API proxy to 127.0.0.1:8081, which returns ECONNREFUSED; home/category/venue content shows existing error UI. No env override, backend start or port change made. This does not invalidate asset/layout checks, but business-data preview is not green.
- Static CSS fixture: `docs/evidence/2026-11-29-branding-login-preview.html` links actual source CSS/resources, labeled non-authenticating. No production form override or claim of live Keycloak runtime validation.
- Fresh production Google login after logo upload: explicitly app-logout → Google broker, expected new client/callback, authorized account selected → frontend authenticated=true, same_subject=true, expected_issuer=true, buyer_role=true, `/api/v1/me=200`.
- Fresh Facebook login after logo upload: app-logout → new Facebook app/exact callback → repeat consent → frontend authenticated=true, same_subject=true, expected_issuer=true, buyer_role=true, `/api/v1/me=200`. Subject-comparison marker removed.
- Google skipped a full new consent page for the already-consenting account; saved logo verified in Branding, but its final consent-screen display is NOT VERIFIED. Facebook repeat consent loaded images but app-logo image was not independently identified, so saved/persisted PASS does not claim exact consent rendering.
- CSS fixture desktop/mobile: 440px desktop card; no horizontal overflow at 390px; controls ≥48px, visible focus outline. Actual source CSS and image loaded. Register/error/profile/link-existing runtime screens remain NOT RUN because this theme has not been deployed to a real Keycloak runtime.
- Lint FAIL/exit 2: existing npm lint script cannot locate an ESLint configuration; no configuration added just to hide the failure. Build PASS includes a >500KB chunk-size warning; no unrelated bundle refactor.
- Read-only review command initially failed on Windows default cp1252 decode of UTF-8 CSS inside ConfigMap; rerun uses explicit UTF-8. Build-output summarizer also hit cp1252 encoding of a checkmark; subsequent run escapes non-ASCII console output. Neither required a product change.

## Final review / completion boundary

- Final review: **self-review (no subagent tool)**. Reviewed new generator/test sources, scoped frontend/theme diff, ConfigMap data/binaryData and deployment diff. Deployment changed only two image mount items; metadata, replicas, Recreate strategy, image and env unchanged.
- F1: PNG/ICO sizes tested; 32px image viewed, 16px ICO frame extracted for visual review. SVG remains self-contained.
- F2: all six mounted payloads match source byte-for-byte; theme SVG/ICO match canonical frontend asset bytes. Regeneration byte-stable on this toolchain.
- F3: inherited forms retained, no FTL overrides. Fixture mobile focus/48px controls/no-overflow checked. Full real Keycloak register/error/linking runtime remains NOT RUN, not waived by fixture.
- F4: both correct provider apps have persisted logo readback. OAuth chooser/repeat-consent does not independently prove full new-logo consent rendering; leave that display check NOT VERIFIED.
- F5: fresh Google and Facebook token-exchange/API checks passed; no production frontend/theme rollout, and live frontend still reports old Vite favicon as expected.
- No Critical/Important source defects identified in self-review. Deferred minors: existing >500KB frontend chunk warning (no bundle refactor). Existing missing ESLint config is a failed verification, not a PASS or a hidden warning.
- Runtime limits: Google remains Testing, Meta remains unpublished; no public eligibility change. Email-delivery/linking SMTP failure from previous task not fixed by branding.
- User-owned unrelated working-tree modifications preserved; no commit/push, deploy/restart, port/credential/identity changes. Local preview server stopped after checks; file-based CSS preview can still be opened.

## Production execution — approved 2026-11-29

- Target verified: SSH `ft84` / host `ip-172-31-41-236`, namespace `flash-ticket`, UID `892b4b51-fcda-40d5-838a-fab35e25885e`; frontend/keycloak 1/1 Ready. Workers ft176/ft0 reachable, amd64. Maintenance marker absent.
- Existing frontend image: `ghcr.io/levanminh04/flash-ticket-platform/frontend@sha256:6fa25d29b887ba0d0b54630ac50abfa406ce3aad07c91f063716609812b0f24a`; existing Keycloak image remains `ghcr.io/levanminh04/flash-ticket-platform/keycloak@sha256:5f5c136f4cfda97569f1c158a1d3ba2d987f6e792c7e4fccd8eb5961719c9c54`.
- Frontend live baseline source `88c68933254ff6f355b6b25e75ab302b3d06ae46`; no committed frontend drift from that baseline to HEAD at preparation. Isolated build context uses that baseline plus ONLY approved branding files/assets.
- Ruling: no Git/registry publishing permission; use a locally built amd64 image imported into existing containerd stores on ft84/ft176/ft0, then deploy immutable digest — avoids publishing uncommitted source, preserves Kubernetes scheduling — cost: image is not in registry and must be made durably pullable before replacing/adding nodes; current-node imports verified before rollout.
- Ruling: use scoped live patches under the same production deploy lock, not full deploy-service script — full script rewrites Keycloak Secret from env, outside branding scope — cost: custom release has its own protected rollback directory and does not pretend to be a Git/CD revision. Existing CD state pointers remain unchanged and this limitation is recorded.
- Production frontend env is a public-only file inside isolated build context, copied from `deploy/https/public.env.example`; no secret or ad-hoc environment overrides. Existing local `.env` not modified.
- Disk checked before imports: ft84 ~5.0GiB free, ft176 ~21GiB, ft0 ~1.2GiB. No disk resize or cleanup of unrelated images.
- Commands executed (local): `python -I .claude/prepare-branding-release.py`; `docker buildx build --platform linux/amd64 --load --tag <content-tag> <isolated-context>` via task script; build exit 0. Inspected image filesystem offline: production auth/gateway URLs and packaged branding assets PASS.
- Executed `python -I .claude/transfer-branding-image.py`: docker save → stream via SSH to `sudo -n k3s ctr images import --digests --platform linux/amd64 -` on ft84/ft176/ft0, all exit 0. Archive 24,999,424 bytes; SHA256 `6d6a07dfae4054694f4e364076bb9b2236debf22682660185efb017fcb0cd6ca`.
- Explicitly registered the exact digest reference using `sudo -n k3s ctr images tag --force <content-tag> <digest-ref>` on all three nodes because import did not expose a consistent repository digest alias. All returned expected reference. No existing image removed.
- New frontend digest: `ghcr.io/levanminh04/flash-ticket-platform/frontend@sha256:7dcd0c1887d47576a1a0aad9d941dfa9d41f5e2866559356e84e47386de57502`; content release `branding-20261129-b9f788ed6d99`.
- Staged only task configmap JSON, request and deploy script under `/opt/flash-ticket-app/branding-releases/20261129-b9f788ed6d99` (mode 700). Ran `python3 <release>/deploy-branding-production.py <release>` via SSH ft84. Script takes existing deploy.lock, confirms namespace UID/old images, saves live frontend/keycloak/configmap snapshots mode 600, patches frontend image then theme payload/mounts, waits for each rollout, and restores snapshots if any step fails. Rollout exit 0: protected rollback snapshots saved; frontend successfully rolled out first, then Keycloak successfully rolled out; final theme data/binaryData equality PASS. No rollback needed or performed.
- Read-only checks via SSH: namespace/workload/node JSON allowlist, deploy state/image matching, `sudo -n k3s ctr version`, image import help and `df -h`. K3s emits configuration-directory permission warnings for non-root kubectl but authorized API requests succeeded; no permission changes made.

## Production gate / rollback

- Source rollback: restore only task-owned asset refs/CSS/theme manifests from their pre-task content; preserve unrelated user edits. Provider logo rollback: previous icons were absent, so removing only new logo through official UI would restore branding baseline, not credentials.
- Production frontend needs an approved image/build + scoped deploy. Keycloak needs the new resources/mounts and a rollout; current 1 Pod/Recreate may interrupt login. No rollout without explicit approval of that boundary.
- Production rollout now completed with user approval. Rollback snapshots retained under `/opt/flash-ticket-app/branding-releases/20261129-b9f788ed6d99/rollback`; no Secret backup/read required. Existing CD pointers were not rewritten to fabricate a committed revision.

## Production acceptance — final

- Rollout output: frontend successful, Keycloak successful, exit 0; Keycloak image unchanged and theme payload matches source. Both workloads observedGeneration equals generation, readyReplicas=1; frontend Pod `frontend-5886477f4b-sx26d` and Keycloak Pod `keycloak-7bb555b5c5-xhvsx` on ft0 Ready.
- Ran local `python -I .claude/verify-branding-production.py`: frontend index references new brand favicon and not Vite; SVG/ICO/32PNG/mark HTTP 200, expected MIME, bytes match canonical files; Keycloak OIDC discovery HTTP 200 with expected issuer.
- Existing Chrome was re-enumerated because old task tabs closed. Opened new production task tab in same user Chrome. Live navbar image `/brand/flash-ticket-mark.svg` loaded, filter=none; favicon links are ICO/PNG/SVG brand paths.
- Real Keycloak login after app logout: header logo present, CSS `flash-ticket-brand-1`, no horizontal overflow at current viewport. Actual resources `/resources/voofs/login/flash-ticket/img/flash-ticket-mark.svg`, CSS and `/img/favicon.ico` each HTTP200. Keycloak serves ICO as application/octet-stream; browser link/resource load worked, not asserted image/x-icon for Keycloak.
- Fresh Google broker after deployment → authorized existing account → frontend: authenticated=true, same_subject=true, expected_issuer=true, buyer_role=true, `/api/v1/me=200`.
- App logout then fresh Facebook broker → repeat consent → frontend: authenticated=true, same_subject=true, expected_issuer=true, buyer_role=true, `/api/v1/me=200`. Temporary subject-comparison marker removed.
- No credential/identity/Secret, datastore, ports, replicas, scheduling policy or unrelated service deployment changed. Keycloak short Recreate interruption accepted beforehand; exact downtime duration not measured. Live register/error/required-action screens and password-only regression remain NOT RUN; fixture tests do not replace them.
- Durability limit: frontend image digest is imported on all three existing nodes, NOT published in registry. New/rebuilt node must import/pull this artifact before scheduling. Git source/CD state has not been updated; future CI deployment from old source may overwrite branding. Commit/push/registry publishing remain unperformed and require separate authorization.
- Previous lint missing-config/local API limitations remain unchanged. Provider public eligibility also unchanged: Google Testing, Meta unpublished.
