# Production social login — execution evidence

- Date: 2026-11-29.
- Spec: `docs/superpowers/specs/2026-11-29-production-social-login-design.md`.
- Plan: `docs/superpowers/plans/2026-11-29-production-social-login-plan.md`.
- Approval: user “Duyệt Native”; run inline with existing Chrome via Chrome DevTools MCP.
- Current state: **Google and Facebook authorized-account E2E PASS; public acceptance incomplete**. Both live Keycloak aliases use their separate new apps. Fresh Google login after credential recovery and Facebook logout/login/reload checks passed with expected issuer, BUYER, `/api/v1/me=200` and the same Keycloak subject. Earlier failures/checkpoints below are historical; final results supersede them.

## Decisions and dependency checks

- Ruling: keep this existing checkout and use this evidence file as the execution ledger — approved work is provider UI configuration plus documents, no product code/commits; user did not request a worktree — cost if wrong: documents share checkout, mitigated by editing only task-owned paths.
- Ruling: use the approved browser RED→GREEN checks rather than adding source/unit tests or SDD task command wrappers — the approved plan targets third-party OAuth/Keycloak configuration, not product code — cost if wrong: manual browser tests do not provide automated regression coverage; do not claim a green project suite.
- Pre-flight T1→T2: Google switch consumes verified target and recoverable Google snapshot; no switch until both exist.
- Pre-flight T1→T3: Facebook switch also consumes existing-link inventory; present/unknown links stop switch, not permission to delete/relink.
- Pre-flight T2/T3→T4: public IDs/status and separate browser login evidence required; admin/test login alone cannot meet public acceptance.
- Ruling: prepare new provider apps independently while rollback is pending, but do not switch Keycloak — setup is reversible and does not change the failing live providers; the spec requires a recovery gate at switch — cost if wrong: unused new apps may remain until approval.
- Ruling: inspect control labels by allowlist, never return arbitrary aria-labels on credential pages — copy-button metadata can contain secret even with input/password filtering — cost if wrong: further credential disclosure; no credential page snapshots or unfiltered button metadata allowed.

## Earlier observed baseline

| Check | Observation |
| --- | --- |
| Google broker from production frontend | FAIL: `400 redirect_uri_mismatch`; callback HTTPS Keycloak `/realms/flash-ticket/broker/google/endpoint` |
| Facebook broker from production frontend | FAIL: OAuthException `191`; callback domain not in app domains |
| Google current client | Ecommerce in old Shop App project; callback belonged to old application |
| Facebook current app | Ecommerce, Development/unpublished |
| Browser | Existing user Chrome session; task tabs opened in same session |

## Task 1 — live baseline / rollback

- Opened official production Keycloak Admin Console at `https://auth.flashticket.sondimid.cloud/admin/`; user completed initial admin login directly. Verified Admin Console loaded; no password received in chat.
- Console reports temporary administrator; no admin-account changes made (outside OAuth scope).
- Verified live Keycloak **26.8.0**, realm `flash-ticket`, public frontend client, standard flow enabled, production redirect/origin, PKCE **S256**.
- Default composite role contains **BUYER**. Built-in first broker login has profile review, unique-user creation and ownership verification (email or reauthentication); no auto-link bypass added.
- Realm contains users; filtered queries `idpAlias=facebook` and `idpAlias=google` (`first=0,max=1`) returned none, both before and after failed Google test. Both provider mappers lists empty. No social identity migration performed.
- Old providers enabled with expected public client IDs; credentials configured. Only allowlisted metadata returned from authenticated Admin client, no token/config secret output.
- User explicitly answered **“Đã lưu an toàn”** for old client IDs/secrets plus provider config in their protected store. Contents not read or received; recovery gate accepted on user confirmation, not independently inspected.
- User separately approved Google User Data Policy acknowledgment and Meta Platform Terms/Developer Policy for **dev-app creation**. No public-publish, review submission or legal/business declaration authorized.

## Task 2 — Google

### New resources

- Searched Flash Ticket in project selector; no project found before creation.
- Created project **Flash Ticket**, ID **`flash-ticket-516213`**, number **`583249716337`**, No organization. Verified dashboard and completed Create Project notification.
- Did not attach billing or enable paid services.
- Created Google Auth Platform branding Flash Ticket / External audience using authorized existing account contact/support email (not recorded here).
- Created Web client **Flash Ticket Production Web**.
- Public client ID: `583249716337-4nakvl03llgm1e8anf37v7d4r6njmth7.apps.googleusercontent.com`.
- Authorized redirect URI: `https://auth.flashticket.sondimid.cloud/realms/flash-ticket/broker/google/endpoint`.
- No JavaScript origins added. Browser authorize request used only `openid profile email`.
- Audience observed **External / Testing**, not In production. No publish or test-user addition performed.

### Security incident and mitigation

- Browser inspection of generated-client dialog returned a copy-button aria-label containing the initial new client secret. It was immediately reported to user; value is not repeated in this file or stored in repo, and was not used in Keycloak.
- User explicitly authorized replacing/disabling that new unused credential. Added replacement secret and disabled the exposed original through official UI confirmation.
- Fresh final readback: first secret **Disabled**, replacement **Enabled**. Replacement value not returned to transcript. Old Ecommerce credentials were not rotated.
- Remaining masked secret UI did not provide a confirmed safe automated transfer. User was asked to handle credential directly; no clipboard read/dump, JSON download or plaintext secret file used.

### Switch attempt, diagnosis and rollback

- User reported entering new secret and Save twice. Live readback still showed old client ID; DOM had new client ID but secret placeholder. User report alone was not treated as persisted config.
- Entered new public client ID using actual keyboard input, then Save; live Admin API confirmed new client ID. Earlier DOM-only preparation had not updated saved form state. Stored secret was retained; value not read.
- From frontend prod: Google broker → new client ID/exact callback → Google account chooser → basic profile/email consent. Original redirect mismatch absent for this test.
- Callback **FAIL**: Keycloak `Unexpected error when authenticating with identity provider`; no authenticated frontend.
- Diagnosed through **read-only Headlamp proxy** on existing cluster `main`, namespace `flash-ticket`:
  - Pod label `app.kubernetes.io/name=keycloak` discovered pod `keycloak-78b9b554c8-4clmf`, Running.
  - Read container `keycloak` logs, last 3600 seconds / max 1200 lines. Returned only error markers/counts, not raw logs or OAuth payload.
  - Log HTTP 200, 7 lines; **`invalid_client` count 1**, **`identity_provider_login_failure` count 1**.
- Verified cause at token-exchange boundary: Google rejected the client authentication pair used in the test. Do not infer which credential field is wrong without validating the actual pair.
- Restored old Google public client ID `567381700445-7gr2kvq4posh4f1fhca0fu3pv5qsvdmn.apps.googleusercontent.com` through authenticated Admin client; verified old ID and enabled=true.
- Secret left unchanged; full old-secret restoration is **NOT independently verified**. Old callback/domain failure remains unresolved. Need valid new matching credential pair supplied safely before another switch.

## Task 3 — Facebook

- Verified no Flash Ticket app before creation. Created app **Flash Ticket**, ID **`1160094329932318`**, Facebook Login use case, no business connected (none available).
- User explicitly authorized Meta terms and completed creation-password checkpoint directly. Verified app dashboard and unpublished state.
- Added App Domains **`flashticket.sondimid.cloud`** and **`auth.flashticket.sondimid.cloud`**, Website **`https://flashticket.sondimid.cloud/`**. Fresh readback after reopening Basic settings confirmed both domains and website persisted.
- Saved valid OAuth redirect URI **`https://auth.flashticket.sondimid.cloud/realms/flash-ticket/broker/facebook/endpoint`**. Reload confirmed callback persisted.
- Client/web OAuth enabled, HTTPS and strict redirect enabled; JavaScript SDK disabled. No extra permission added.
- Basic settings reports missing app icon, privacy policy URL, data-deletion information and category for submission. Wizard also lists **Business Verification and App Review** for publishing.
- Attempt to reveal App Secret triggered another official password checkpoint. User said completed, but fresh browser inspection still shows password dialog. **Do not bypass or claim completed.** App Secret not transferred; Keycloak Facebook provider untouched.
- No publish, review submission, business/legal declaration, app-role or test-user addition performed.

## Continuation — user authorizes direct credential work

- User explicitly requested assistant perform secret work directly: “b làm cho tôi luôn, tôi cho phép”. This authorizes new Flash Ticket client secret management/transfer, not old Ecommerce changes or password/MFA bypass.
- Deleted only the already Disabled/exposed initial secret of the **new** Google client after verifying target; created a fresh secret with Add secret. Old Ecommerce untouched.
- Used official Google secret Copy control → focused Keycloak password input → browser Ctrl+V. No clipboard read, secret-returning evaluation, download or local secret storage. Verified only format booleans, not value.
- Entered new public client ID using actual keyboard input, saved together with pasted fresh secret. Live readback confirmed new expected client ID, enabled=true, trustEmail=false.
- Real production E2E now **PASS**: frontend login → Google chooser/basic consent → Keycloak → frontend authenticated; expected issuer=true, BUYER=true, `/api/v1/me` HTTP **200**.
- Reload check **PASS**: authenticated, same subject, `/me=200`. Then logged out only Flash Ticket application session, traversed Google broker again, selected same authorized account; login **PASS**, same subject=true, issuer=true, BUYER=true, `/me=200`. Temporary subject-comparison sessionStorage removed afterward; no subject/token/profile returned.
- Disabled unused intermediate Google secret after newest secret login passed. Final Google Console state: intermediate Disabled, newest Enabled. Initial exposed secret had already been deleted.
- Final Keycloak metadata: Google uses new app, enabled, trustEmail=false; Google linked user exists after legitimate login. Facebook uses old app, enabled, trustEmail=false.
- Facebook password checkpoint still visible even after user answered completed. Browser inspection confirmed password dialog visible and App Secret not ready; no bypass or secret transfer. Brought exact Meta Basic settings tab to front. Stop only Facebook at this point.
- Google remains External/Testing; did not publish or add test users. Login success here is for authorized current account, not proof of ordinary-user public readiness.

## Continuation — reconnect, alias recovery and Facebook acceptance

- User explicitly repeated permission to copy/setup credentials and reconnected the existing Chrome MCP. Meta App Secret checkpoint was now cleared; no password/MFA bypass or mailbox access performed.
- Copied the new Meta secret through browser UI without returning its value. A stale Keycloak React form remained mounted for Google despite the Facebook route; Save incorrectly wrote Facebook credentials to Google while Facebook still retained its old client. This was reported immediately. Route text alone is not a sufficient target check.
- Corrected Facebook using the authenticated Admin client with explicit alias `facebook`, preserving its representation/config and transferring the secret entirely inside the browser. Restored Google using another freshly generated secret on the new Google client and explicit alias `google`; only a previously Disabled unused new-client secret was deleted to free quota. Old Ecommerce apps/secrets untouched.
- Readback confirmed both expected client IDs and enabled=true. Fresh final readback confirmed trustEmail not enabled for either alias and `first broker login` unchanged. No credential values, raw admin token or full provider representation returned.
- First Facebook request with the new app reached Meta but failed `Invalid Scopes: email`. Added only the already-approved `email` permission. Both `email` and `public_profile` rows subsequently showed **Sẵn sàng thử nghiệm**. No App Review submission or unrelated permission added.
- Fresh Facebook flow reached basic name/profile/email consent, then Keycloak's existing-email ownership gate. Selecting Add to existing account attempted email verification and returned **Failed to send email, please try again later.** This email-delivery path remains FAIL; no SMTP/config change or retry storm performed.
- Used the existing **Try Another Way → Username and password** reauthentication option, which also offered the Google broker. Selected the matching authorized Google account. Keycloak completed ownership verification and linked Facebook to the same pre-existing Keycloak subject. No password supplied, trustEmail enabled, identity deletion or manual account merge. Matching email selected the account to authenticate; successful Google authentication, not email equality alone, proved ownership.
- First completed Facebook flow: authenticated=true, expected_issuer=true, buyer_role=true, me_http_status=200, same_subject_as_prior_google=true. Admin readback confirmed a Facebook-linked user now exists.
- Logged out only the Flash Ticket application session and started Facebook again through the new app. Meta repeat consent → Keycloak → frontend **PASS**, same_subject=true, expected_issuer=true, buyer_role=true, me_http_status=200. Reload repeated the same successful checks.
- Then logged out the application and performed a fresh standalone Google login after recovery, verifying new public client ID and exact Google callback before account selection. **PASS**: authenticated=true, same_subject=true, same_subject_as_facebook=true, expected_issuer=true, buyer_role=true, me_http_status=200. Reload also passed.
- Temporary subject-comparison sessionStorage entries removed; temporary Admin-client helper removed; stale unsaved Keycloak form discarded by reload. Browser clipboard cleared via write-only operation, without reading clipboard contents. Meta Basic settings reloaded to dismiss the revealed-secret state. No secret screenshots or downloads created.
- Google client secret inventory changed during recovery; earlier intermediate Disabled/newest Enabled descriptions are historical. No further secret cleanup was performed after recovery; an additional previously working new-client secret may remain enabled. The exposed initial secret had already been deleted. Do not infer the current inventory from historical bullets.

## Task 4 — acceptance / final observed state

| Check | Google | Facebook |
| --- | --- | --- |
| Separate app/client exists | PASS | PASS |
| Callback configured in new app | PASS — fresh authorize with expected client/callback | PASS — fresh Meta consent and successful callback |
| Basic domains/website persisted | Not required for broker origins | PASS |
| New provider credential active in Keycloak | PASS — freshly retested after recovery | PASS — new app and successful token exchange |
| Broker → authenticated frontend | PASS | PASS |
| Issuer / BUYER / `/api/v1/me` after social login | PASS / PASS / HTTP 200 | PASS / PASS / HTTP 200 |
| Repeated login same subject | PASS after reload and app logout/login | PASS after reload and app logout/login |
| Existing-email ownership linking | Google reauthentication used to prove existing account ownership | PASS — linked through verified Google authentication |
| Email-verification delivery path | Not separately tested | FAIL — Keycloak failed to send linking email; alternative verified reauthentication succeeded |
| Missing-email profile fixture | NOT RUN | NOT RUN |
| Ordinary-user public E2E | NOT VERIFIED / External Testing | NOT VERIFIED / Chưa đăng |

- Final authenticated Admin API readback: both providers enabled and use expected new clients; trustEmail not enabled; first broker login unchanged. Account-linking happened only through legitimate authentication. No identity deleted or reassigned manually.
- Fresh Google Audience readback: **External / Testing**, Publish app available, and a message requiring completion of Branding configuration before publishing. No publish or test-user additions performed.
- Fresh Meta dashboard readback: **Chưa đăng**; Business Verification and App Review remain listed. Basic settings still lists required app icon, privacy policy, data-deletion information and category. No publish, review submission, business/legal declaration or role/test-user additions performed.
- Password login regression: NOT RUN; no authorized application password test credential exercised. Google-based reauthentication is not proof of password-login regression coverage.
- No product code, env, topology/port changes, restart, deploy, user deletion or automatic account linking. No booking/payment data created for tests.
- Git commit/push: NOT RUN; not authorized by task.
- Review: self-review of actions/allowlisted live metadata; no independent reviewer/subagent. This is browser acceptance evidence, not a green project test suite.
- Final isolated Python document scan: 3 task documents; Google-secret/JWT/personal-email/raw-OAuth-code patterns all false; no trailing whitespace; exit 0. Plan has 21 checked execution steps and 4 explicitly documented unchecked exception/fixture steps. Scoped `git diff --check` passed. This covers documents only, not the conversation transcript; the earlier disclosed new secret incident remains recorded above without its value.

## Outstanding acceptance / limits

1. Both providers work through production Keycloak for the authorized account tested. Do not restore the old failing credential pairs.
2. Public acceptance is **incomplete**: Google is Testing with Branding incomplete; Meta is Chưa đăng with publishing/review/business and policy requirements unresolved. No ordinary-user account E2E has been run.
3. Email-based linking verification failed to send mail. Existing verified Google reauthentication succeeded for this account; email-only account recovery/linking remains unverified or blocked. No SMTP diagnosis/fix authorized or performed here.
4. Password regression and missing-email profile fixtures remain NOT RUN. New-client secret inventory cleanup beyond the documented actions is not verified.
5. Preserve rollback material/current credentials in protected storage; never put credential values in documents/chat. Publishing, legal policy content and review submissions still require their own authorization.
