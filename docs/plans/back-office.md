# Back Office (Web) — Plan (pending approval)

Status: **DRAFT, needs approval.** Plan only. No production code until the owner approves.
Goal: a web back office that beats Toast Web and Square Dashboard for full-service and
multi-location groups, at $0/month. All rules in `CLAUDE.md` apply (long cents + ISO-4217,
FLSA tip pools, card-fee-on-tips blocks, JSpecify, no `double`).

---

## 1. What exists now

| Area | Today | Where |
|---|---|---|
| Tenancy | `merchant` -> `location` (state, timezone, currency, `uses_tip_credit`, CA 80/80 flags). No group/region level. | `V1__baseline.sql` |
| Menu | `menu_item`, `modifier_group`, `modifier_option`, `menu_item_modifier_group`, `inventory_item` / `inventory_consumption`. **Every row is owned by one `location_id`.** No categories, dayparts, price levels, publish/versions. Read-only API. | `menu/MenuController` `GET /locations/{id}/menu`, `GET .../inventory`, `PUT .../eighty-six` |
| Tax | `tax_rule` by state/category/channel, `rate_ppm`, effective dates; profile keeps recent rules for offline orders; `orders.sold_on`. Read-only API. | `menu/TaxProfileController`, `V7__orders_sold_on.sql` |
| Tips & labor | `employee` (one location, `role` text, manager/supervisor/owner/BOH flags), `tip_pool`, `tip_pool_member` with DB checks that forbid managers, supervisors and 20%+ active owners; pools freeze on close. Domain: `TipPoolPolicy`, `TipDistributor`, `TipFeeCalculator`, `OvertimeCalculator`, `TippedWage`. **No API, no time clock, no PINs.** | `V1`–`V3`, `backend/domain/.../labor` |
| Devices & auth | Device enrollment + bearer token (SHA-256 at rest), deny-by-default `DeviceAuthFilter`; KDS one-time tickets; QR tokens. **No human user login, no roles.** | `device/*` |
| Orders/payments | Commit, coursing, split checks, Stripe Connect payments, webhook, ledger (`journal_txn/line`, `CARD_SETTLEMENT`). | `order/*`, `payment/*`, `ledger/*` |
| Web | Preact KDS and guest QR pages only. **No admin pages.** | `web-kds-qr/src/{kds,guest}` |
| Audit | `course_transition`, `realtime_event`, `processed_client_mutation` are partial trails. No actor-level audit log. | — |

---

## 2. Gaps vs Toast and Square (ranked by impact for groups)

| # | Gap | Toast / Square today | Impact |
|---|---|---|---|
| G1 | **Human auth + roles + location scoping** (owner, group admin, GM, staff). Nothing in the back office can ship without it. | Toast jobs + access permissions, per-location jobs [T7][T8]; Square permission sets, location-limited access [S1][S2] | Blocker |
| G2 | **Group-level catalog with publish to many locations** (one item, many locations; targets; versioned publish). Today each location copies its own rows. | Toast menu entity "target" + "owner", Publish Config to many locations [T1][T2][T3]; Square item library with price overrides by location [S5] | Very high |
| G3 | **Menu editing API**: categories/menus, modifier CRUD, per-location price overrides, dayparts (menu availability), channel visibility. | Toast availability vs visibility, price levels, menu-specific pricing [T4][T5][T6]; Square price overrides, bulk CSV [S5] | Very high |
| G4 | **Staff, time clock, tip pools as a product** (PIN clock-in, shifts, jobs with wage per location, pool rules UI, preview). Domain rules exist, no API. | Toast Tips Manager (pooling vs sharing, intervals, preview) [T9][T10]; Square personal passcodes + time tracking [S1][S3] | High |
| G5 | **Reports + exports** (sales summary, net sales, PMIX, labor, tips, payouts & fees, voids/comps/discounts) with multi-location rollup and CSV. | Toast PMIX, labor summary, location overview, CSV/Excel/PDF export, nightly export [T11][T12][T13]; Square net sales = sales − returns − discounts/comps [S4] | High |
| G6 | **Discounts and promos** (open/fixed/%, item/check scope, schedule = happy hour, location scope, manager approval). No table exists. | Square automatic discount rules by time/item/location [S6]; Toast permission 3.1 manager discounts [T8] | Medium-high |
| G7 | **Actor-level audit log** (who did what, who approved, before/after) for menu, price, discount, void, tip, time-entry edits. | Toast says it **cannot** show which access code approved an action [T14]; time-entry audit only [T15] | Medium (and a differentiator) |
| G8 | Restaurant groups/regions (rollups by brand/region, group-scoped admins). | Toast restaurant groups (targets, archived not deleted) [T3] | Medium |

Differentiators to keep: $0 software (Square gates permission sets and restaurant reports behind Plus [S1][S4]); full audit with approver (G7); FLSA checks enforced in the database, not just UI.

---

## 3. Data model changes (Flyway `V8`..`V13`, one per slice group)

All new tables carry `merchant_id` (tenant key) and money as `bigint *_cents` + `char(3) currency`.

- **Groups** `location_group(id, merchant_id, name, archived_at)`, `location_group_member(group_id, location_id)`. Groups archive, never delete (as Toast).
- **Users & roles**
  - `app_user(id, merchant_id, email citext unique per merchant, display_name, password_hash, mfa_secret_enc, disabled_at)`; external IdP later.
  - `role(id, merchant_id, name, system_key)` with seeded `OWNER`, `GROUP_ADMIN`, `GM`, `SHIFT_LEAD`, `STAFF`; `role_permission(role_id, permission)` where `permission` is a closed enum (`MENU_EDIT`, `MENU_PUBLISH`, `PRICE_EDIT`, `DISCOUNT_APPLY_MANAGER`, `VOID`, `REPORTS_SALES`, `REPORTS_LABOR`, `TIPS_MANAGE`, `TIME_EDIT`, `STAFF_MANAGE`, `AUDIT_READ`, ...).
  - `role_grant(user_id, role_id, scope_kind ('MERCHANT','GROUP','LOCATION'), scope_id)`. Effective permission = union of grants whose scope covers the location.
  - `employee` gains `merchant_id`, `app_user_id null`, `pos_pin_hash`; new `employee_job(employee_id, location_id, job_code, wage_cents, tipped bool, is_manager, is_supervisor)` so one person works many locations. FLSA flags move to job level; the pool snapshot keeps existing checks.
- **Catalog (group level)**
  - `catalog_item(id, merchant_id, name, tax_category, temp, default_course, base_price_cents, currency, version)`; `menu_item` becomes the **published per-location projection** (keeps POS/KDS read path unchanged).
  - `catalog_target(entity_kind, entity_id, scope_kind, scope_id)` (Toast "target"); `catalog_price_override(item_id, location_id | price_level_id, price_cents)`; `price_level(id, merchant_id, name)`.
  - `menu(id, merchant_id, name)`, `menu_section(menu_id, name, sort)`, `menu_section_item`; `menu_availability(menu_id, dow_mask, start_local time, end_local time)` evaluated in `location.timezone`; `menu_visibility(menu_id, channel in POS/QR/ONLINE)`.
  - Modifier groups/options get the same `merchant_id` + target + override pattern.
  - `menu_publish(id, merchant_id, requested_by, created_at, status)`, `menu_publish_location(publish_id, location_id, snapshot_hash, applied_at, error)`.
- **Time clock** `time_entry(id, employee_id, location_id, job_code, clock_in timestamptz, clock_out, break_minutes, source ('POS','WEB_EDIT'), edited_by)`; overtime by workweek via `OvertimeCalculator`.
- **Tip rules** `tip_policy(id, location_id, interval ('DAY','SERVICE_PERIOD'), basis ('HOURS','POINTS'), job_points jsonb)`; `tip_policy_contributor(policy_id, job_code, pct_ppm)` lets managers **contribute** but never receive [L1][L2].
- **Discounts** `discount(id, merchant_id, name, kind ('PCT','FIXED','OPEN'), pct_ppm, amount_cents, scope ('CHECK','ITEM'), requires_permission, schedule jsonb, active)`, targets via `catalog_target`; `order_discount(order_id, line_id null, discount_id, amount_cents, applied_by, approved_by)`.
- **Void/comp** `order_line_void(line_id, reason_code, voided_by, approved_by, at)`.
- **Audit** `audit_event(id, merchant_id, location_id null, actor_user_id | actor_employee_id | actor_device_id, approver_id null, action, entity_kind, entity_id, before jsonb, after jsonb, at, request_id)`, append-only (revoke UPDATE/DELETE from app role; trigger rejects both).
- **Reporting** read models refreshed at order close: `report_daily_location(location_id, business_date, gross_cents, discounts_cents, comps_cents, voids_cents, net_cents, tax_cents, tips_cents, svc_charge_cents, card_fees_cents, app_fee_cents)`, `report_item_daily(...)` for PMIX, `report_labor_daily(...)`. `business_date` = existing `orders.sold_on`.

## 4. API changes (`/api/v1/admin/**`, user-session auth only)

| Method + path | Permission |
|---|---|
| `POST /admin/session`, `DELETE /admin/session`, `POST /admin/session/mfa` | public / self |
| `GET/POST/PATCH /admin/users`, `/admin/roles`, `/admin/role-grants` | `STAFF_MANAGE` at merchant or group scope |
| `GET/POST/PATCH /admin/location-groups` | `OWNER`, `GROUP_ADMIN` |
| `GET/POST/PATCH /admin/catalog/items`, `/modifier-groups`, `/menus`, `/price-levels`, `/items/{id}/price-overrides` (`If-Match: version`) | `MENU_EDIT`, `PRICE_EDIT` |
| `POST /admin/publishes` `{scope}` -> 202; `GET /admin/publishes/{id}` per-location status | `MENU_PUBLISH` on every target location |
| `GET/POST/PATCH /admin/employees`, `/employees/{id}/jobs`, `/time-entries` | `STAFF_MANAGE`, `TIME_EDIT` |
| `POST /time-clock/punch` (device route, PIN in body) | device token + PIN |
| `GET/PUT /admin/locations/{id}/tip-policy`; `POST .../tip-pools/{id}/preview`; `POST .../close` | `TIPS_MANAGE` |
| `GET/POST/PATCH /admin/discounts` | `MENU_EDIT` |
| `GET /admin/reports/{sales,pmix,labor,tips,payouts,voids-discounts}?locations=..&from=..&to=..` (`Accept: text/csv` for export) | `REPORTS_SALES` / `REPORTS_LABOR` on every requested location |
| `GET /admin/audit?entity=..&actor=..` | `AUDIT_READ` |

Web: new `web-kds-qr/src/admin/` Preact app (catalog, publish, staff, tips, reports, audit). Same bundle, separate route, no LAN mode.

---

## 5. TDD slices (each: RED tests committed first, then minimal code)

- **B1 — Admin users and sessions.** `AdminSessionIT.loginSetsHttpOnlySecureSameSiteStrictCookie`, `.wrongPasswordIsGeneric401AndRateLimited`, `.disabledUserCannotLogin`, `PasswordHashTest.argon2idParamsMeetFloor`, `AdminAuthFilterTest.adminPathsRejectDeviceTokens`, `.devicePathsRejectAdminCookies`.
- **B2 — Roles, grants, scope.** `PermissionResolverTest.locationGrantDoesNotLeakToSiblingLocation`, `.groupGrantCoversMemberLocationsOnly`, `.merchantOwnerCoversAll`, `TenantIsolationIT.userOfMerchantACannotReadMerchantBById` (every admin GET/PATCH, table-driven), `RoleGrantIT.cannotGrantPermissionYouDoNotHold`.
- **B3 — Audit log.** `AuditEventIT.everyAdminMutationWritesOneEvent`, `.updateAndDeleteOnAuditEventAreRejected`, `AuditRedactionTest.neverStoresPinPasswordOrPan`, `AuditIT.approverRecordedSeparatelyFromActor`.
- **B4 — Location groups.** `LocationGroupIT.archiveHidesFromTargetsButKeepsHistory`, `.locationInOtherMerchantRejected`.
- **B5 — Group catalog items + per-location price override.** `CatalogPriceTest.overrideBeatsPriceLevelBeatsBase`, `.priceIsLongCentsWithCurrencyMatchingLocation`, `CatalogItemIT.staleIfMatchReturns412`, `.targetOutsideUserScopeIs403`.
- **B6 — Modifier groups/options at group level.** `ModifierCatalogIT.minMaxSelectValidated`, `.negativeDeltaAllowedButFinalLineNeverBelowZero`, `.overrideByLocation`.
- **B7 — Publish to many locations.** `MenuPublishIT.publishProjectsIntoMenuItemPerTargetLocation`, `.unchangedLocationGetsNoNewVersion`, `.onePartialFailureDoesNotRollBackOthers`, `.publishEmitsMenuChangedSseUnder100ms`, `.posSnapshotStaysReadableDuringPublish`, `.needsMenuPublishOnEveryTarget`.
- **B8 — Menus, dayparts, channel visibility.** `MenuAvailabilityTest.evaluatesInLocationTimezoneAcrossDst`, `.overnightWindowCrossesMidnight`, `.overlappingMenusRejectedForSameChannel`, `GuestMenuIT.qrHidesPosOnlyMenus`.
- **B9 — Employees with jobs across locations + POS PIN.** `EmployeeJobIT.onePersonTwoLocationsTwoWages`, `PinTest.pinHashedAndUniquePerLocation`, `.pinAttemptsLockAfterFive`.
- **B10 — Time clock + edits.** `TimeClockIT.punchInTwiceIsIdempotentByClientId`, `.editRequiresTimeEditAndIsAudited`, `OvertimeIT.workweekOvertimeOnFullMinimumWageNotCashWage`.
- **B11 — Tip policy and pool preview/close.** `TipPolicyIT.managerJobCanContributeButNeverReceives`, `.supervisorAndTwentyPctActiveOwnerExcluded`, `.bohExcludedWhenLocationUsesTipCredit`, `.previewMatchesCloseToTheCent`, `.closedPoolIsFrozen`, `TipFeeIT.cardFeeDeductionBlockedInCaMeMaDe`, `.feeDeductedOnlyOnTipPortionNeverRoundedUp`.
- **B12 — Discounts and comps.** `DiscountTest.pctUsesPpmAndRoundsHalfUpToCent`, `.discountNeverExceedsLineOrCheck`, `.scheduledDiscountUsesLocationTimezone`, `DiscountIT.managerDiscountNeedsApproverWithPermission`, `TaxIT.discountReducesTaxableBaseTipsStayNonTaxable`.
- **B13 — Voids with reason + approver.** `VoidIT.voidAfterKitchenSendNeedsApprover`, `.voidRestoresInventoryAtomically`, `.voidWritesAuditWithReason`.
- **B14 — Sales summary + rollup.** `SalesReportIT.netEqualsGrossMinusDiscountsCompsVoids`, `.businessDateIsSoldOnNotUtcDate`, `.rollupAcrossLocationsSameCurrencyOnly`, `.locationOutsideScopeIs403NotFiltered`.
- **B15 — PMIX + voids/discounts report.** `PmixReportIT.modifiersCountedSeparately`, `.voidQuantityShownNotInNet`.
- **B16 — Labor + tips report.** `LaborReportIT.hoursOvertimeAndLaborPctOfNet`, `TipsReportIT.tipsByEmployeeMatchClosedPools`.
- **B17 — Payouts and fees.** `PayoutReportIT.feesFromLedgerMatchStripeBalanceTxn`, `.applicationFeeShownSeparatelyFromProcessorFee`.
- **B18 — CSV export.** `CsvExportIT.centsRenderedAsDecimalStringNotFloat`, `.formulaInjectionCellsPrefixed`, `.streamsLargeRangeWithoutLoadingAll`.
- **B19 — Admin web shell.** Vitest: `AdminRoutes.test.hidesNavForMissingPermission`, `CatalogEditor.test.showsConflictOn412`, `PublishStatus.test.pollsPerLocationStatus`.

Order: B1–B3 first (no admin route ships without auth, scope, audit). Then catalog B4–B8, labor B9–B11, money edits B12–B13, reports B14–B18, UI B19 in parallel from B5.

---

## 6. Security notes

- **Two principal types, never mixed.** Device bearer tokens stay on device routes; admin routes take only a session cookie (`HttpOnly; Secure; SameSite=Strict`, short idle timeout, rotation on login). `AdminAuthFilter` is deny-by-default like `DeviceAuthFilter`.
- **CSRF**: SameSite=Strict plus a double-submit token on all non-GET admin calls.
- **Passwords**: Argon2id; generic error; per-IP and per-account rate limits; MFA required for `OWNER` and anyone with `PRICE_EDIT`, `TIPS_MANAGE` or `STAFF_MANAGE`.
- **PINs** (changed in B9, §15) are 6 server-made digits stored as a keyed HMAC (HKDF per merchant from `squaretoast.pin.key`), not Argon2id: a million values fall to any offline guess, so the secret key is the wall. Five wrong PINs lock the device for 15 minutes; PINs are never logged and work only on an enrolled device at a store where the person holds a job.
- **Tenant isolation**: every query filters on `merchant_id` taken from the session, never from the request. Resolve the target location first, then check the permission for that location's scope. Unknown or foreign ids return 404, not 403, so ids do not leak. Add Postgres row-level security on `merchant_id` as a second wall (open question Q4).
- **Least privilege**: a user cannot grant a permission or scope they do not hold. Owner removal needs a second owner.
- **FLSA in the database**: keep the `tip_pool_member` checks; add a check that a contributor-only manager row can never get a payout share. The UI never offers managers, supervisors or 20%+ active owners as recipients [L1][L2].
- **Card fee on tips**: `TipFeeCalculator` stays the only code path; CA/ME/MA/DE hard-blocked server-side, whatever the UI sends.
- **PCI**: the back office never shows PAN. Reports show only brand + last4 from Stripe.
- **Audit**: append-only, redacts secrets, records actor + approver + request id; reading it needs `AUDIT_READ`. Retain at least 3 years (FLSA payroll records).
- **CSV exports**: neutralize `= + - @` cells; exports are audited.
- `/security-review` on B1, B2, B3, B9, B11, B12, B13, B17.

---

## 7. Open questions for the owner

1. **Identity**: own email+password+TOTP first, or SSO (Google/Microsoft/Okta) from day one for groups?
2. **Catalog migration**: move existing per-location `menu_item` rows into `catalog_item` automatically (dedupe by name+price), or start groups fresh?
3. **Publish model**: explicit "Publish" button (Toast style [T2]) or live save with optional scheduled publish?
4. **Row-level security** in Postgres now (more safety, harder tests) or app-level filtering only for v1?
5. **Tip interval**: support "per service period" and "per order" like Toast [T10], or only per business day for v1?
6. **Managers contributing to pools**: allow it (legal under FLSA [L1]) or keep the stricter "managers never in pools" rule?
7. **Multi-currency groups** (e.g. US + Canada): roll up per currency only, or add FX later?
8. **Payroll export** target: generic CSV only, or adapters (Gusto, ADP) later?
9. **Retention** for audit and time entries: 3 years minimum OK, or longer?

---

## Sources

- [T1] https://doc.toasttab.com/doc/platformguide/platformMenuManagerMenuAndMultiLocationRestaurants.html
- [T2] https://doc.toasttab.com/doc/platformguide/platformPublishingMenuManagerChanges.html
- [T3] https://doc.toasttab.com/doc/platformguide/creatingEditingAndHidingRestaurantGroups.html
- [T4] https://support.toasttab.com/en/article/Settings-Menu-Availability
- [T5] https://doc.toasttab.com/doc/platformguide/adminUsingPriceLevels.html
- [T6] https://support.toasttab.com/article/Building-Happy-Hour-Menus-w-Menu-Specific-Pricing-1493004445781
- [T7] https://doc.toasttab.com/doc/platformguide/adminUnderstandingTheJobsAndPermissionsTabInEnterpriseEnvironments.html
- [T8] https://support.toasttab.com/article/Access-Permissions-Reference
- [T9] https://support.toasttab.com/en/article/Pooling-Tips-and-Tipping-Out
- [T10] https://support.toasttab.com/en/article/Common-Tip-Policies
- [T11] https://support.toasttab.com/en/article/Product-Mix-PMIX-Report-Overview
- [T12] https://support.toasttab.com/en/article/Labor-Reports-Overview
- [T13] https://support.toasttab.com/en/article/Locations-Reports-Overview
- [T14] https://support.toasttab.com/en/article/Can-I-see-which-POS-access-code-was-used-to-allow-an-employee-to-clock-in-early
- [T15] https://support.toasttab.com/article/Run-A-Time-Entries-Audit-Report
- [S1] https://square.com/help/us/en/article/6430-setting-up-your-employees-with-square-for-restaurants
- [S2] https://square.com/help/us/en/article/5822
- [S3] https://square.com/help/us/en/article/5591
- [S4] https://squareup.com/help/us/en/article/8579-review-daily-sales-for-your-restaurant
- [S5] https://squareup.com/help/us/en/article/8242-create-item-price-overrides-for-multiple-locations-in-square-dashboard
- [S6] https://squareup.com/help/gb/article/6606-happy-hour-and-discounts-with-square-for-restaurants
- [L1] https://www.dol.gov/agencies/whd/fact-sheets/15b-managers-supervisors-tips-flsa
- [L2] https://www.dol.gov/agencies/whd/fact-sheets/15-tipped-employees-flsa

## 8. B1–B3 build notes (approved by the owner 2026-11-27)

Decisions taken for v1 (open questions Q1, Q4):
- Own email + password first. **MFA (TOTP) moves to slice B1b**, before any owner goes live. SSO later.
- Tenant isolation is checked in the app layer; Postgres row-level security is deferred.
- Email is unique across all users (`lower(email)` unique index), so login needs no merchant picker.
- The first owner of a merchant is created by an operator SQL/CLI step. There is no public sign-up.

B1 — sessions (`V8__admin_users_sessions.sql`, package `com.squaretoast.admin`)
- `app_user(id, merchant_id, email, display_name, password_hash, disabled_at, created_at)`.
- `admin_session(token_hash bytea pk, user_id, csrf_hash, created_at, last_seen_at, expires_at, revoked_at)`.
- `admin_login_attempt(email_lower, ip, at, ok)`.
- Password hashes: Argon2id via `spring-security-crypto` + BouncyCastle, m=19456 KiB, t=2, p=1 (OWASP floor). The hash is PHC-encoded.
- Login: `POST /api/v1/admin/session` `{email,password}`.
  - Success sets cookie `st_admin`: 256-bit random, SHA-256 at rest, `HttpOnly; Secure; SameSite=Strict; Path=/api`. It returns `{userId, merchantId, csrfToken}`.
  - Unknown email, wrong password and disabled user all get the same 401. An unknown email still runs one dummy hash, so timing doesn't reveal which emails exist.
  - 5 failures for an email within 15 min, or 50 from one IP, → 429 with `Retry-After`, even when the password is right.
- Sessions: 30 min idle, 12 h absolute. `DELETE /admin/session` revokes and clears the cookie. `GET /admin/session` returns who you are.
- CSRF: every non-GET admin call needs `X-CSRF-Token` matching the session's token (synchronizer token).
- Two filters, never mixed: `DeviceAuthFilter` skips `/api/*/admin/**`; `AdminAuthFilter` guards exactly those, deny by default, accepts only the cookie and ignores `Authorization`.

B2 — roles and scope (`V9__roles_grants_groups.sql`)
- `Permission` is a Java enum, mirrored by a check constraint.
- System roles (`merchant_id` null, `system_key`) are seeded: OWNER (all), GROUP_ADMIN, GM, SHIFT_LEAD, STAFF.
- `role_grant(id, user_id, role_id, scope_kind, scope_id, granted_by, created_at)`. Minimal `location_group` and `location_group_member` (B4 adds the API and archiving).
- `PermissionResolver` is pure: grants + a location's merchant and groups → its permissions.
- Admin API in this slice:
  - `GET /admin/locations`, `GET` and `PATCH /admin/locations/{id}` (`LOCATION_EDIT`);
  - `GET /admin/users`;
  - `GET /admin/roles`;
  - `POST` and `DELETE /admin/role-grants`.
- Foreign or unknown ids → 404. Missing permission on your own merchant's location → 403.
- To grant a role you need `STAFF_MANAGE` at that scope and every permission of the role at that scope.
- The last OWNER grant can't be revoked.

B3 — audit (`V10__audit_event.sql`)
- `audit_event` as in §3.
- A trigger rejects UPDATE and DELETE.
- `AuditLog.record(...)` runs in the same transaction as the change.
- Keys like password, pin, pan, card, cvv, token and secret are redacted from before/after.
- Login (ok and failed), logout, location edit, grant and revoke each write exactly one event.
- The approver is a separate column from the actor.

### B1–B3 as built (audit and security review, 2026-11-27)
- Sessions have no `expires_at` column. The 30 min idle and 12 h limits come from `last_seen_at` and `created_at`.
- The approver column is `approver_user_id`. An `approver_employee_id` comes with POS approvals.
- A failed login for an unknown email writes no audit event, because there is no merchant to file it under. It is kept in `admin_login_attempt`. A 429 writes neither.
- The last-owner guard counts only owners who are not disabled.
- UPDATE and DELETE on `audit_event` are blocked by triggers. Revoking those rights from the app's database role waits for the deploy's role split.
- Fixed from the security review:
  - only an OWNER at merchant scope can grant or revoke OWNER;
  - `GET /admin/users` lists only people with a grant where the caller has STAFF_MANAGE;
  - login uses `pg_try_advisory_xact_lock`, so a busy lock gives 429 at once.
- Open, for the owner to decide:
  - (decided: the lock is per email and address, with a cap of 100 failures from all addresses together);
  - the IP limit needs the proxy's forwarded address once deployed;
  - a small timing gap between known and unknown emails.

## 9. B1b two-step login (TOTP) and B1c first owner (approved 2026-11-28, MFA for every user)

Build choices made while writing the tests (they refine the draft below):
- One `admin_invite` table, not `owner_invite`: `kind` OWNER (new owner, no user yet) or ENROLL (an existing user after an MFA reset, who must also give their current password). The invite holds the sealed pending secret between `POST /admin/setup/start` and `/finish`; 5 wrong codes kill it.
- Recovery codes are looked up by their SHA-256 alone (`XXXX-XXXX-XXXX-XXXX`, 80 bits; case and dashes ignored). No prefix needed with a fast hash.
- A good code writes `ADMIN_LOGIN` (as today) rather than a second `MFA_VERIFIED` event; wrong codes write `MFA_FAILED`. The new owner's setup writes `OWNER_CREATED`.
- Re-enroll: `POST /admin/me/mfa/enroll` (current code) then `/enroll/confirm` (code from the new secret). Codes on these routes count toward the login lock.
- Redaction gains the words `totp`, `recovery` and the bare key `code` (`currencyCode` stays readable).
- Without `squaretoast.mfa.key` the MFA routes return 503; `squaretoast.mfa.require-key=true` (prod) refuses to start.
- After review: wrong codes also have their own cap of 10 per account per 15 min across all addresses, which a good login does not clear (`admin_login_attempt.factor`). Responses that carry a secret, codes or a link send `Cache-Control: no-store`. A new OWNER link expires older ones, and finishing one locks the merchant row.
- Still open (before deploy): the per-email `pg_try_advisory_xact_lock` lets someone hammering a victim's email make the victim's own login answer 429 for a moment; trusted-proxy client IPs (also open from B1).

Why: §6 wants MFA before an owner goes live. This draft was reviewed against RFC 6238, RFC 4226 and the OWASP MFA guidance. Its fixes are marked (R#).

**Decision for the owner:** require MFA for **every** back-office user. This is simpler and closes the "grant mid-session skips MFA" gap (R7). The alternative is to require it per request for anyone who holds OWNER, STAFF_MANAGE, PRICE_EDIT or TIPS_MANAGE, worked out through `PermissionResolver`, including custom and group grants.

B1b — TOTP
- **Data (`V11`):**
  - `app_user` gains `mfa_secret_enc`, `mfa_key_id`, `mfa_enabled_at`, `mfa_last_step bigint`.
  - `mfa_recovery_code(user_id, lookup_prefix, code_hash, used_at)`.
  - `admin_session` gains `mfa_verified_at`, `pending boolean`, `mfa_failures int`.
- **Secret:** 20 random bytes (160 bits, RFC 4226 R6), shown in Base32 in an `otpauth://totp/SquareToast:{email}?issuer=SquareToast` URI (R10).
- **Encryption at rest:** AES-256-GCM with a random 96-bit nonce, and the user id as associated data, so a ciphertext copied to another user fails.
  - The key comes from `SQUARETOAST_MFA_KEY`, recorded as `mfa_key_id` so keys can rotate.
  - In prod the app refuses to start without the key. With no key, setup returns 503 (R9).
- **Codes:** 6 digits, 30 s steps. We accept the current step and one step back only (R12).
  - Reuse is blocked atomically: `update app_user set mfa_last_step = ? where id = ? and coalesce(mfa_last_step, -1) < ?`. 0 rows means failure (R3).
  - Tests use the RFC 6238 Appendix B vectors (8 digits; we compare the last 6) and the RFC 4226 Appendix D HOTP vectors (R12).
- **Pending session (R5, R6):**
  - A right password for an MFA user creates a *pending* session: 5 min life, at most 5 code tries, and `mfaRequired: true` in the reply.
  - `AdminAuthFilter` reads `pending` and allows only `POST /api/{v}/admin/session/mfa`, `GET /admin/session` (so the UI can show the code screen) and `DELETE /admin/session`.
  - On a right code, the pending row is revoked and a new session row starts, with a new cookie and a new CSRF token. The 12 h limit counts from MFA.
  - Sessions that already exist when a user turns MFA on are revoked.
- **Brute force (R1, R3):**
  - A right password writes `ok` to `admin_login_attempt` only once the code passes, so passing the password never resets the code-failure count.
  - `POST /session/mfa` takes the same `pg_try_advisory_xact_lock` and the per email and address limit. Recovery-code tries count too.
- **Enrollment (R2):** a user's first enrollment happens only inside the B1c setup link or an invite link, never from a password-only session.
  - To re-enroll or make new recovery codes, you need a current code or a recovery code.
  - Every MFA change revokes the user's other sessions and writes an audit event.
- **Recovery codes (R8):** 10 codes of at least 50 random bits, shown once. Each is stored as SHA-256 with a short lookup prefix, not Argon2, so a guess costs one hash. `POST /admin/me/mfa/recovery-codes` replaces the whole set.
- **Lost phone (R13):** an OWNER can reset another user's MFA. This writes `MFA_RESET`, and the user must enroll again through an invite link.
- **Audit:**
  - events: `MFA_ENABLED`, `MFA_VERIFIED`, `MFA_FAILED`, `MFA_RECOVERY_USED`, `MFA_RESET`, `MFA_DISABLED`;
  - the code itself is never in a payload (R14), and the redaction list gains `code`.
- **Tests:**
  - `TotpTest.rfc6238VectorsMatch`, `.rfc4226HotpVectorsMatch`, `.oneStepBackAcceptedTwoStepsRejected`
  - `MfaCryptoTest.tamperedCiphertextIsRejected`, `.ciphertextMovedToAnotherUserIsRejected`
  - `MfaIT.pendingSessionReachesOnlyTheMfaRoutes`, `.pendingSessionExpiresIn5Min`, `.verifyRotatesCookieAndCsrf`, `.passwordSuccessDoesNotResetMfaFailures`, `.sameCodeInParallelSucceedsOnce`, `.recoveryCodeWorksOnce`, `.reEnrollNeedsACurrentCode`, `.enablingMfaRevokesOtherSessions`, `.userWithoutMfaIsSentToSetup`, `.customRoleWithStaffManageNeedsMfa`, `.codeNeverInAuditPayload`

B1c — first owner, with no public sign-up (R4, R11)
- `V8` requires `app_user.password_hash`, so the owner is not created up front. Instead, `owner_invite(token_hash, merchant_id, email, expires_at, used_at)` holds a pending owner.
- A one-off CLI runner (`--squaretoast.bootstrap.owner`, run once and exits, without starting the web server) takes a merchant id and an email. It refuses if the email already exists or the merchant already has an owner. It prints the one-time link **once** to stdout, never to logs, and audits `OWNER_INVITED`.
- The link carries the token in the URL fragment (`/admin/setup#t=…`). The page POSTs it, so it never reaches Referer headers or proxy logs.
- On that one page the owner sets a password **and** enrolls MFA. `app_user`, the OWNER grant and `mfa_enabled_at` are written in one transaction, so there is never a moment with a password and no MFA.
- The link works once and expires after 24 h.
- The same invite pattern is used later for staff invites (B9).
- Tests: `BootstrapIT.inviteWorksOnceAndExpires`, `.refusesExistingEmail`, `.refusesWhenMerchantHasAnOwner`, `.ownerGetsPasswordAndMfaTogether`, `.linkNeverInLogs`.

Open questions for the owner:
1. Require MFA for every back-office user? (recommended)
2. Add passkeys (WebAuthn) later? Codes first either way.

## 10. B4 location groups (approved 2026-11-28; open questions kept as drafted: only the owner changes groups, a location may be in several groups)

Why: groups exist in the database since V9 (B2 uses them for group-scoped grants), but nobody can create or change one yet. Multi-location owners (the Toast/Square group customers) need this before group menus (B5–B7).

- **Who may change groups:** creating, renaming, archiving and changing members needs `LOCATION_EDIT` **and** `STAFF_MANAGE` at merchant scope (in practice the owner). Reason: adding a location to a group silently gives everyone with a grant on that group power over the new location, so a group admin must not be able to widen their own reach.
- **Who may read:** `GET /admin/location-groups` lists every group for a merchant-scope caller; anyone else sees only the groups they hold a grant on. Foreign ids are 404 with an empty body, as in B2.
- **Archive, never delete (as Toast):** `archived_at` is set; the group and its history stay.
  - **An archived group's grants stop applying.** `AdminAccess.groupsOf` skips archived groups, so a GM granted on an archived group loses access to its locations.
  - Archived groups can't take new members or new grants (409); unarchive is out of scope.
- **Names:** 1–80 chars, unique per merchant among live groups (partial unique index on `lower(name) where archived_at is null`).
- **Data (`V14`, since kds-ops holds V12/V13):** the partial unique index, plus a `check (length(name) between 1 and 80)`.
- **API:**
  - `GET /admin/location-groups`, `GET /admin/location-groups/{id}` (with member ids);
  - `POST /admin/location-groups` `{name, locationIds}`;
  - `PATCH /admin/location-groups/{id}` `{name}`;
  - `PUT /admin/location-groups/{id}/locations/{locationId}` and `DELETE …` for membership;
  - `POST /admin/location-groups/{id}/archive`.
- **Audit:** `GROUP_CREATED`, `GROUP_RENAMED`, `GROUP_ARCHIVED`, `GROUP_MEMBER_ADDED`, `GROUP_MEMBER_REMOVED`, written in the same transaction.
- **Tests:**
  - `LocationGroupIT.ownerCreatesRenamesAndArchives`
  - `.archiveHidesFromTargetsButKeepsHistory`
  - `.archivedGroupGrantsNoLongerApply`
  - `.groupAdminCannotAddALocationToTheirOwnGroup`
  - `.locationInOtherMerchantRejected` (404, nothing written)
  - `.duplicateLiveNameIs409ButArchivedNameIsReusable`
  - `.nonOwnerSeesOnlyTheirGroups`
  - `.everyChangeWritesOneAuditEvent`

Open questions for the owner:
1. Should a group admin be allowed to rename their own group? (Draft says no; only the owner changes groups.)
2. Can a location belong to more than one group? (V9 allows it, Toast allows it. Draft keeps it.)

---

## 11. B5 group catalog items + price overrides (approved 2026-11-28 with the drafted defaults: GMs lack PRICE_EDIT, price levels included, location-owned items allowed)

Why: today every location copies its own `menu_item` rows, so a 10-location group edits a burger 10 times (gap G2/G3). B5 adds one item at the business level, with a base price and per-location overrides. Publishing into `menu_item` (what the POS, KDS and QR read) is B7, so B5 changes nothing the POS sees.

- **Who:** `MENU_EDIT` to create or change items; `PRICE_EDIT` to change base price or any override. Scope rules:
  - an item is owned at a scope (`MERCHANT`, `GROUP` or `LOCATION`, as Toast's "owner"); you need the permission at that scope to change it;
  - an override for a location needs `PRICE_EDIT` at that location (a GM may price their own store; GMs lack `PRICE_EDIT` today, so in practice group admins and owners);
  - foreign ids are 404 before any 403, as in B2/B4.
- **Price rule (most specific wins):** location override, else price-level price, else base price. All `long` cents; the item's currency must equal each target location's currency, else 422.
- **Price levels:** `price_level(id, merchant_id, name, archived_at)` and `location.price_level_id null` (e.g. "Airport", "Downtown"). Toast and Square both have this; Square only via per-location overrides.
- **Concurrency:** every item has `version`; PATCH needs `If-Match: "<version>"`, a stale one is 412, a missing one is 428.
- **Archive, never delete:** archived items keep history and leave future publishes.
- **Data (`V15`):**
  - `catalog_item(id, merchant_id, owner_scope_kind, owner_scope_id, name 1–120, tax_category, temp, default_course, base_price_cents bigint >= 0, currency fk, version, archived_at)`;
  - `price_level`, `catalog_price_level_price(item_id, price_level_id, price_cents)`;
  - `catalog_price_override(item_id, location_id, price_cents)`, pk `(item_id, location_id)`;
  - triggers keep every row inside one merchant (as V9).
  - `catalog_target` waits for B7 (publish), since nothing reads targets before then.
- **API:**
  - `GET/POST /admin/catalog/items`, `GET/PATCH /admin/catalog/items/{id}`, `POST …/{id}/archive`;
  - `PUT/DELETE /admin/catalog/items/{id}/price-overrides/{locationId}` `{priceCents}`;
  - `GET/POST/PATCH /admin/price-levels`, `PUT/DELETE /admin/catalog/items/{id}/price-levels/{levelId}`;
  - `GET /admin/catalog/items/{id}/prices?locationId=` returns the resolved price and where it came from (`OVERRIDE`, `LEVEL`, `BASE`).
- **Audit:** `CATALOG_ITEM_CREATED`, `_UPDATED` (before/after), `_ARCHIVED`, `PRICE_OVERRIDE_SET`, `PRICE_OVERRIDE_REMOVED`, `PRICE_LEVEL_*`.
- **Tests:**
  - `CatalogPriceTest.overrideBeatsPriceLevelBeatsBase`, `.priceIsLongCentsWithCurrencyMatchingLocation`
  - `CatalogItemIT.staleIfMatchReturns412`, `.missingIfMatchReturns428`, `.targetOutsideUserScopeIs403`, `.foreignItemIs404`
  - `.menuEditWithoutPriceEditCannotChangePrice`, `.groupOwnedItemNotEditableByOtherGroupAdmin`
  - `.archivedItemIsFrozen`, `.everyChangeWritesOneAuditEvent`
  - `PriceLevelIT.locationOnLevelGetsLevelPrice`, `.archivedLevelFallsBackToBase`

Open questions for the owner:
1. Should a GM (one store) be able to set their own store's price? (Draft: no, GMs lack `PRICE_EDIT`; owner can grant a custom role.)
2. Add price levels now, or only per-location overrides (simpler, what Square does)? (Draft: both.)
3. Can a location-owned item exist (a store's own special), or only business/group items? (Draft: yes, allowed.)

### B5 as built (audit 2026-11-28)
- Location price levels are set with `PUT /admin/locations/{id}/price-level/{levelId}` and `DELETE /admin/locations/{id}/price-level` (PRICE_EDIT at that store); the draft API had no route for it.
- Creating an item needs MENU_EDIT **and** PRICE_EDIT at its owner scope, since it sets a price. "Can't be priced here" (not sold at that store, or another currency) is 422.
- A GROUP item is sold only at locations in that group while the group is live.
- The Sonnet audit found no CLAUDE.md break and nothing high or medium. Fixed: the price lookup now gives 404 for a foreign location before any 403.
- Open (low), for B7 or later:
  - a price change on an override or level doesn't bump the item `version`;
  - archive needs no `If-Match`;
  - "is this location covered" is checked only in the app, not in the DB;
  - anyone who can see an item can read its price at any store of the merchant;
  - lists aren't paginated, and the item list runs 2 queries per item.

---

## 12. B6 group modifier groups and options (approved 2026-11-29 with the drafted defaults: a GM may add their own store's groups, priced options need PRICE_EDIT; no price levels for modifiers; nested modifiers later)

Why: today `modifier_group` and `modifier_option` belong to one location (V1), so "Burger temp" or "Add cheese" is rebuilt at every store. B6 adds them to the catalog, like B5 did for items, so one group can be linked to many catalog items and priced per store. Publishing into the per-location tables the POS reads is B7, so B6 changes nothing the POS, KDS or QR see.

- **Who:** follows B5.
  - MENU_EDIT at the owner scope creates and changes groups and options, and links groups to items.
  - Any price change needs PRICE_EDIT where it applies: the option's base delta at the owner scope, an override at that location.
  - Foreign ids are 404 before any 403.
- **Rules:**
  - `min_select >= 0`, `max_select >= 1`, `max_select >= min_select`, and `min_select` ≤ the number of live options (checked when linking and when archiving an option), else 422.
  - Option price deltas may be negative ("no cheese, -$0.50"); the line can never go below zero, which the existing commit check (S7-6) still enforces.
  - A group may be linked only to items whose owner scope is inside the group's scope (a store's group can't go on a business-wide item), else 422.
  - Same currency as the item, else 422.
  - Archive, never delete. An archived group or option is frozen and drops out of future publishes.
  - `If-Match` on group PATCH (412 stale, 428 missing), as in B5.
- **Data (`V16`):**
  - `catalog_modifier_group(id, merchant_id, owner_scope_kind, owner_scope_id, name 1–80, min_select, max_select, version, archived_at)`;
  - `catalog_modifier_option(id, group_id, name 1–80, price_delta_cents bigint, currency, sort, archived_at)`;
  - `catalog_item_modifier_group(item_id, group_id, sort)`, pk `(item_id, group_id)`;
  - `catalog_option_price_override(option_id, location_id, price_delta_cents)`;
  - same-merchant triggers, as in V15.
- **API:**
  - `GET/POST /admin/catalog/modifier-groups`, `GET/PATCH …/{id}`, `POST …/{id}/archive`;
  - `POST …/{id}/options`, `PATCH /admin/catalog/modifier-options/{id}`, `POST …/{id}/archive`;
  - `PUT/DELETE /admin/catalog/modifier-options/{id}/price-overrides/{locationId}` `{priceDeltaCents}`;
  - `PUT/DELETE /admin/catalog/items/{itemId}/modifier-groups/{groupId}` `{sort}`.
- **Audit:**
  - `MODIFIER_GROUP_CREATED`, `_UPDATED`, `_ARCHIVED`;
  - `MODIFIER_OPTION_CREATED`, `_UPDATED`, `_ARCHIVED`;
  - `OPTION_PRICE_OVERRIDE_SET`, `_REMOVED`;
  - `ITEM_MODIFIER_GROUP_LINKED`, `_UNLINKED`.
- **Tests:**
  - `ModifierCatalogIT.minMaxSelectValidated`, `.minSelectAboveLiveOptionsIs422`
  - `.negativeDeltaAllowedButFinalLineNeverBelowZero` (resolver unit test: item price + deltas, floor check)
  - `.overrideByLocation`, `.overrideOutsideScopeIs403`, `.foreignIdsAre404`
  - `.storeGroupCannotLinkToBusinessItem`, `.archivedGroupAndOptionFrozen`
  - `.staleIfMatchReturns412`, `.everyChangeWritesOneAuditEvent`

Open questions for the owner:
1. Can a store manager (GM) add their own store's modifier group, for example a local side? (Draft: yes for groups without a price change; adding priced options needs PRICE_EDIT.)
2. Should modifier prices also follow price levels (the "Airport" level from B5)? (Draft: no, only base plus per-store override, to keep it simple; levels can come later.)
3. Nested modifiers (a choice that opens another group, like "Side → Salad → Dressing")? (Draft: not in B6; Toast has them, so a later slice.)

### B6 as built (audit 2026-11-29)
- Group and option PATCH reject changing the owner or the currency (400); make a new one instead. A DB trigger now also blocks any change to the owner scope or merchant of a catalog group or item.
- An option can't be added in another currency while its group is linked to an item in a different one (422), and an option override must match the store's currency (422).
- Archiving an option of a linked group is 422 if it would leave fewer live options than `min_select`. Raising `min_select` on a linked group is checked the same way.
- The Sonnet audit found no CLAUDE.md break. It found two mediums, both fixed: the currency check on new options, and the fixed owner scope.
- Open (low), for B7 or later:
  - linking needs only MENU_EDIT, so a user can attach a group that already has priced options (as planned);
  - group archive needs no `If-Match` and keeps its links, so B7 must skip archived groups;
  - the group list runs several queries per group.

---

## 13. B7 publish the catalog to stores (approved 2026-11-29 with the drafted defaults: GMs cannot publish, no import of store menus, no scheduled publishes)

Why: B5 and B6 built one catalog, but the POS, KDS and QR still read each store's own `menu_item`, `modifier_group` and `modifier_option` rows (V1). B7 copies the catalog into those rows, so a group admin changes a burger once and every store gets it. Toast calls this "publish"; Square pushes changes straight away. B7 does it on purpose, with a preview first, so nothing changes mid-shift by accident.

- **Who:** `MENU_PUBLISH` at each target store (owners and group admins today; GMs lack it). Foreign ids are 404 before any 403.
- **What a publish does, per store, in one transaction:**
  - every live catalog item that covers the store becomes (or updates) one `menu_item`, with its price resolved by B5's rule (override, then level, then base);
  - every live modifier group linked to those items becomes (or updates) a `modifier_group`, its options become `modifier_option` rows with the store's delta (override, else base), and the links become `menu_item_modifier_group`;
  - rows are updated in place, never deleted, so past orders keep their `menu_item_id` and `modifier_option_id`;
  - an item or option that was archived, unlinked, or no longer covers the store is set `active = false`.
- **What publish never touches** (the store keeps them): `kds_station_id`, `visible_pos`, `visible_qr`, inventory links and 86 state. Hand-made store rows that never came from the catalog are left alone.
- **Safety:**
  - open orders keep their snapshot prices (`order_line.unit_price_cents`), so a publish never changes a check already rung in;
  - before writing, the server checks that every published item's cheapest valid choice (base price plus the most negative deltas it must pick) is not below zero, else 422 with the item named;
  - the item's currency must match the store's, else 422 (as B5);
  - a publish writes all of a store's rows or none.
- **Preview:** `GET /admin/catalog/publish/preview?locationId=` lists what would be added, changed (with old and new price) and turned off, plus a `catalogVersion`. `POST /admin/catalog/publish` `{locationIds, catalogVersion}` publishes; if the catalog changed since the preview, 412.
  - This needs a merchant `catalog_version` bumped on every catalog change (closes the B5 low "price changes don't bump the version").
- **Devices find out:** after a publish, the store's menu version goes up and the existing availability stream (SSE) sends a `MENU_CHANGED` event, so the POS, KDS and QR reload the menu. A device that is offline reloads when it reconnects.
- **Data (`V17`):**
  - `catalog_publication(catalog_kind ('ITEM','GROUP','OPTION'), catalog_id, location_id, store_row_id)`, pk `(catalog_kind, catalog_id, location_id)`: which store row each catalog row became;
  - `publish_run(id, merchant_id, location_id, catalog_version, actor, published_at, added, changed, deactivated)`;
  - `merchant.catalog_version bigint`, `location.menu_version bigint`;
  - same-merchant triggers, as in V15 and V16.
- **Audit:** one `CATALOG_PUBLISHED` per store, with the counts and the `publish_run` id.
- **Tests:**
  - `CatalogPublishIT.publishCreatesStoreRowsWithResolvedPrices`, `.republishUpdatesInPlaceAndKeepsOrderHistory`
  - `.archivedOrUncoveredItemIsDeactivatedNotDeleted`, `.storeOnlyFieldsSurvivePublish` (station, visibility, 86)
  - `.previewMatchesPublish`, `.staleCatalogVersionIs412`, `.needsMenuPublishAtEachStore` (GM 403), `.foreignLocationIs404`
  - `.lineThatCouldGoBelowZeroBlocksPublish`, `.publishIsAllOrNothingPerStore`, `.publishSendsMenuChanged`
  - `.openOrderKeepsSnapshotPrice`, `.everyPublishWritesOneAuditEventPerStore`

Open questions for the owner:
1. Can a GM publish their own store? (Draft: no; GMs lack `MENU_PUBLISH`, and the owner can grant a custom role.)
2. Bring each store's existing hand-made menu into the catalog? (Draft: not in B7; a one-time import tool can come later.)
3. Scheduled publishes ("Monday 6 am")? (Draft: not in B7; publish by hand now, schedules later.)

### B7 as built (audit 2026-11-29)
- Every live catalog group that covers a store is published there, even before an item uses it; links are made only for published items.
- `merchant.catalog_version` is bumped by DB triggers on every catalog, price-level, group-membership and store-currency change. Publish locks the merchant row, so the catalog stays still while it is copied.
- A publish with nothing to change still writes its `publish_run` and audit event, but keeps the menu version and sends no `menu` event. Only rows that differ are rewritten.
- A publication whose store row was removed by hand is forgotten and the row is made again.
- The public stream now carries `menu` events (only the new menu version), next to `availability`.
- The audit found no CLAUDE.md break and nothing high. Fixed: no-op publishes, missing store rows, the store-currency bump, a group with fewer options than its minimum (422), and a location guard on option updates.
- Open (low), for later:
  - the below-zero check ignores hand-made groups still linked to a catalog item at the store;
  - publishing turns back on a catalog item the store switched off by hand (stores should use 86 or visibility instead);
  - the POS, KDS and QR clients don't yet reload on the `menu` event (client work);
  - the order snapshot test is folded into `republishUpdatesInPlaceAndKeepsOrderHistory`.

## 14. B8 menus, dayparts and channels (approved 2026-11-29 with the drafted defaults: overlap allowed, POS may ring closed items, no menu prices, renumber V12/V13 on kds-ops)

Why: stores today have one flat list of items, with no sections ("Burgers", "Drinks") and no times. Toast and Square both let a group build menus once, show them only at set hours ("Lunch 11–3", "Happy hour") and only on chosen channels [T4][T6]. B8 adds that to the catalog, and B7's publish carries it to every store.

- **What a menu is:** a named list of sections, each an ordered list of catalog items. An item may sit in many menus. A menu has:
  - an owner scope (MERCHANT, GROUP or LOCATION). It can hold only items whose scope covers the menu's (same or wider), so a store menu may hold business-wide items, but a business-wide menu cannot hold one store's item;
  - hours: zero or more windows of (days of the week, start, end) in the store's own `location.timezone`; no windows means all day, every day. Day mask bit 0 is Monday, bit 6 is Sunday (ISO order);
  - channels: one or more of `POS`, `QR` (`ONLINE` is reserved for later, no online ordering exists yet).
- **What a guest or server sees:** an item shows on a channel when it is in at least one menu that is open now on that channel, and the store's own `visible_pos` / `visible_qr` still allows it. B8 also makes the POS honour `visible_pos`, which it ignores today (`MenuController` passes `id -> true`). 86 is separate: a closed item is hidden, an open 86'd item shows as 86'd, as now. Modifier options follow their item. Menus may overlap (Food and Drinks open at once is normal). A store with no published menus behaves as today: every active item shows.
- **Time rules** (one pure class, `MenuHours`):
  - a window with end before start crosses midnight (Fri 22:00–02:00 is open Saturday 01:00) and belongs to the day it starts;
  - times are compared as local wall-clock times, so on DST days a window simply follows the clock: a start inside the skipped hour opens at the first valid time after it (that instant is its `nextChangeAt`), and in the repeated hour a boundary counts at its first occurrence;
  - each view gives `nextChangeAt` (the next open or close, as an instant) so clients reload then, with no server timer;
  - the view also carries each menu's `hours` and the store `timezone`, so an offline POS (Android) evaluates them itself with the same rules (a Kotlin port of `MenuHours`, tested with the same cases).
- **Ordering:**
  - QR: the server refuses an item that is not open on QR now, with a new refusal code `ITEM_CLOSED` naming the item (today a hidden item gives `INVALID_ORDER`). Checked at order commit, like 86.
  - POS: the server accepts it, because the offline outbox may commit an order rung in just before close. The POS hides closed items, and shows them under "Closed now" for a manager to ring by hand.
- **Who:** `MENU_EDIT` at the menu's scope to create and change menus, sections, hours and channels (as items). No prices live in menus in B8 (menu-specific prices, like Toast's happy hour pricing [T6], come with B12 discounts or later).
- **Admin API** (If-Match on every PATCH, as B5):
  - `GET/POST /admin/catalog/menus`, `GET/PATCH /{id}`, `POST /{id}/archive`;
  - `PUT /admin/catalog/menus/{id}/sections` replaces the whole ordered list of sections and items in one go (simpler for a drag-and-drop UI than per-row calls);
  - hours and channels are fields on the menu PATCH.
  - 422 for: an item that does not cover the menu's scope, an empty channel list, a window with start equal to end, a bad day mask.
- **Publish (extends B7):** live menus that cover the store are copied to new store tables with the same in-place, never-delete rule; `catalog_publication.catalog_kind` gains `MENU` and `SECTION`. Archived or uncovered menus are turned off. Preview lists menu changes too.
  - Child rows (hours, channels, section items) have no catalog id of their own, so publish replaces them as a whole for each store menu. They hold no order history, so this is safe. Sections keep stable rows through `SECTION`.
  - A section skips items not published to that store (outside its scope, or archived).
  - A menu change bumps `location.menu_version` and sends the `menu` event, as items do.
- **Data (`V18`):**
  - catalog side: `catalog_menu(id, merchant_id, owner_scope_kind, owner_scope_id, name, version, archived_at)`, `catalog_menu_section(id, menu_id, name, sort)`, `catalog_menu_section_item(section_id, item_id, sort)`, `catalog_menu_hours(menu_id, dow_mask 1..127, start_local time, end_local time)`, `catalog_menu_channel(menu_id, channel)`;
  - store side: `menu(id, location_id, name, active)`, `menu_section`, `menu_section_item`, `menu_hours`, `menu_channel`;
  - alter `catalog_publication`'s kind check to add `MENU` and `SECTION`, and replace `catalog_publication_same_merchant()` (today any unknown kind falls into the OPTION branch);
  - replace `bump_catalog_version()` with branches for the new tables (sections, items, hours and channels find their merchant through the menu), plus triggers on each;
  - same-merchant and owner-fixed triggers; `@NullMarked` on any new package.
- **Views:** the POS and QR menu JSON gains `menus: [{id, name, openNow, sections: [{name, itemIds}]}]` and `nextChangeAt`; the flat item list stays, so old clients keep working.
- **Audit:** `CATALOG_MENU_CREATED`, `_CHANGED`, `_ARCHIVED`, with before and after.
- **Tests:**
  - `MenuHoursTest.evaluatesInLocationTimezoneAcrossDst`, `.startInSkippedHourOpensAfterTheGap`, `.boundaryInRepeatedHourCountsOnce`, `.overnightWindowCrossesMidnight`, `.overnightSundayWrapsToMonday`, `.noWindowsMeansAlwaysOpen`, `.nextChangeAtIsTheNextBoundary`
  - `CatalogMenuIT.menuHoldsOnlyItemsCoveringItsScope`, `.sectionsReplaceAtomically`, `.patchNeedsIfMatch`, `.gmCanEditOwnStoreMenuOnly`, `.badHoursAre422`
  - `CatalogPublishIT.publishCopiesMenusAndTurnsOffArchivedOnes`, `.sectionSkipsItemsNotAtTheStore`, `.menuChangeBumpsCatalogVersion`
  - `GuestMenuIT.qrHidesPosOnlyMenus`, `.qrHidesClosedMenus`, `.qrOrderForClosedItemIs422`, `.storeWithNoMenusShowsEverything`
  - `DeviceMenuIT.posAcceptsOrderForClosedItem`, `.posHidesItemsNotVisibleOnPos`, `.viewCarriesHoursAndTimezone`
  - Android: `MenuHoursTest` (same cases as the backend)

Open questions for the owner:
1. Should overlapping menus on one channel be refused? (Draft: no, overlap is allowed; the earlier list named `overlappingMenusRejectedForSameChannel`, but Food and Drinks open together is normal, as in Toast.)
2. Can the POS ring an item whose menu is closed? (Draft: yes, under "Closed now"; QR cannot.)
3. Menu-specific prices (happy hour)? (Draft: not in B8.)
4. V12 and V13 are held by the kds-ops branch, so they will land after V14–V18. Turn on Flyway `outOfOrder` for that merge, or renumber them? (Draft: renumber them on that branch before it merges, so production never runs out of order.)

### B8 as built (audit 2026-11-29)
- Menus, hours and channels are in `V18`; the API is `/admin/catalog/menus` as planned. Hours use day names (`MON`..`SUN`) in the API and a mask in the database.
- Sections have no stable ids: the catalog side replaces them on each `PUT .../sections`, and publish replaces a store menu's sections, hours and channels whole. So `catalog_publication` gained only `MENU`, not `SECTION`. Nothing references a section, so nothing is lost.
- `MenuHours` turns each window into real instants. A start in a skipped hour opens when the clock jumps; a boundary in a repeated hour counts once (its first time).
- Guest QR: only items in an open QR menu show, and an order for any other item is refused with `ITEM_CLOSED` and the item id. The POS lists every active, POS-visible item, plus its menus with `openNow`, hours, the store `timezone` and `nextChangeAt`. Sections never name an item the view leaves out.
- The full suite passed (306 tests) after the feature commit, before the audit fixes.
- The audit found no CLAUDE.md break and nothing high. Fixed: section ids for hidden items, archive audit before and after, and far fewer queries on the guest path (one query each for hours and sections).
- Open (low), for later:
  - the Android POS has no Kotlin `MenuHours` yet, and the POS, KDS and QR clients do not use menus or reload on `menu` (client work);
  - the version-bump triggers fire per row, so one big `PUT .../sections` bumps `catalog_version` many times (harmless, a hot row);
  - a store with menus but none on QR shows guests nothing (as planned); the admin UI should warn;
  - a store menu section holding a hand-made store item always looks changed on publish.

## 15. B9 employees, jobs across locations and POS PIN (approved 2026-11-29 with the drafted defaults: server-made 6-digit PIN, keyed HMAC, any manager or supervisor job bars the store's pool, PIN alone at sign-in, new WAGE_EDIT, renumber kds-ops migrations)

Why: today `employee` is one row per store with one role and the FLSA flags on it, and no Java code uses it. A server who works two stores is two people, with two names in reports and two tip histories. Toast and Square both keep one person with many jobs, a wage per job, and one passcode for the POS [T7][S1]. B9 builds that, so B10 (time clock) and B11 (tip pools) have a real person and a real job to point at.

- **Jobs** are defined once per business, like Toast's jobs [T7]: `job(id, merchant_id, name, tipped, is_manager, is_supervisor, boh, default_wage_cents, archived_at, version)`. The FLSA flags live here, on the job, not on the person. Only `STAFF_MANAGE` at MERCHANT scope creates or changes a job, because one change reaches every store.
- **A person** (`employee`) belongs to the business: name, owner equity and active-management flag (FLSA 20% owner rule), an optional link to an `app_user` (back-office login), a PIN, `archived_at`, `version`.
- **An assignment** (`employee_job`) is a person doing a job at a store, with its own wage: `(id, employee_id, job_id, location_id, wage_cents, currency, wage_needs_review, ended_at, version)`. One person may hold many jobs at many stores. Assignments end, never delete (B10 time entries will point at them).
- **Wage floor, in the database too:** a wage must be at least the state profile's `min_wage_cents`, or `min_cash_wage_cents` for a tipped job at a tip-credit store (422 from the API; a trigger on `employee_job` is the last wall). Turning off `job.tipped` or `location.uses_tip_credit` is refused while it would leave an open assignment under the floor. For a tipped job, `wage_cents` is the cash wage; B10 computes overtime on the full minimum wage using `job.tipped` (CLAUDE.md 5). The profile has no city or county minimums yet; noted, not solved here.
- **Who sees and edits whom:**
  - you see a person when you hold `STAFF_MANAGE` at a scope covering any store where they have an open assignment (MERCHANT scope sees everyone, including people with no assignment yet). So creating a person below MERCHANT scope needs a first assignment at a store you manage, in the same request;
  - you add, change or end an assignment only at a store you hold `STAFF_MANAGE` over. Assignments at stores outside your scope show only as a count ("works at 2 other stores"), never the store, job or wage;
  - wages need `WAGE_EDIT` at that store as well (new permission, seeded on OWNER, GROUP_ADMIN and GM), so a shift lead can run the team without seeing pay. Wage changes are audited with before and after;
  - name: any manager who can see the person. PIN reset: only if the person's linked user holds no permission, at any store you share, that you do not also hold there; otherwise MERCHANT scope only. Otherwise a GM could reset an owner's PIN and sign in with the owner's rights (§6: nobody hands out more than they hold);
  - owner equity, owner active-management and the app-user link: MERCHANT scope only (they decide FLSA and back-office access). The link is one user per person, same merchant;
  - foreign or hidden ids are 404, as everywhere, including `?location=` for a store you cannot see.
- **FLSA, moved to job level** (the database stays the last wall, as now):
  - the tip-pool eligibility triggers read the person's open assignments at the pool's store. A person is barred from a pool there if **any** of those jobs is manager or supervisor, or they are a 20%+ active owner, or (at a tip-credit store) any of those jobs is BOH. Barring on any job is the safe reading of the DOL rule [L1];
  - changing a job's flags, adding, changing or ending an assignment at the pool's store, or changing the owner fields (which stay on `employee`) is refused while it would make someone in an open pool ineligible or leave them with no job at that store (the same rule as V2's employee trigger, which also refused a store move);
  - the triggers lock the person's `employee_job` rows at that store and the location row `FOR SHARE`, keeping V2/V3's protection against a concurrent promotion;
  - `tip_pool_member` keeps its snapshot columns and checks unchanged; `role_snapshot` holds the job names at that store, comma-joined.
- **PIN:**
  - the server makes the PIN: 6 random digits, unique in the business, shown once to the manager who asked (`POST /admin/employees/{id}/pin`); a new one replaces the old. A chosen PIN would need a "PIN taken" error, and that error tells the person a coworker's PIN;
  - stored as `HMAC-SHA256(merchant key, pin)`, unique per merchant, where the merchant key is derived with HKDF from a server secret (`squaretoast.pin.key`, 32 bytes, required in production, like the MFA key) and the merchant id. This changes §6, which said Argon2id: a 6-digit PIN has only a million values, so any hash falls to an offline guess by someone holding the database; the secret key is the real wall, and HMAC lets the database index it, which a salted Argon2 cannot. §6 is updated in the same PR;
  - the PINs themselves are never kept, so a key rotation means issuing every PIN again; `pin_key_id` only says which key made a row;
  - never logged, never in audit (the existing redaction already covers `pin`), never returned after the first time; the response carries `Cache-Control: no-store`.
- **POS sign-in:**
  - `POST /api/v1/device/staff-session {pin}` with the device token. It finds the person by PIN, then requires an open assignment at the device's own store; otherwise the same generic 401 as a wrong PIN;
  - it returns `{employeeId, displayName, jobs at this store, permissions, token, expiresAt}`. The token lasts one shift (12 hours), is bound to that device, and is stored hashed. It dies on sign-out (`DELETE`), a new PIN, the person's archive, their last assignment there ending, or the device being revoked;
  - `permissions` are worked out on every request, not at sign-in, from the linked `app_user`'s grants at that store (B2's resolver), so a disabled user or a removed grant takes effect at once. No link means none. They are capped to a POS-safe list (`VOID`, `DISCOUNT_APPLY_MANAGER`, `TIME_EDIT`); permissions §6 puts behind MFA (`PRICE_EDIT`, `TIPS_MANAGE`, `STAFF_MANAGE`) never come through a PIN;
  - B12 and B13 approvals will ask for the approver's PIN again at that moment, with a per-person lock (that PIN names someone), so a guessed PIN on a shared device is not enough;
  - 5 wrong PINs from one device within 15 minutes lock that device's PIN sign-in for 15 minutes (429 with `Retry-After`). A wrong PIN names nobody, so the lock is on the device. A valid PIN for someone with no job at this store counts as wrong. There is no store-wide lock (one bored person could shut a store at dinner); instead 20 wrong PINs across a store in 15 minutes writes a `STAFF_PIN_ALERT` audit event for managers. Device lockouts are audit events too (`STAFF_PIN_LOCKED`); ordinary sign-ins are not;
  - attempts go in `staff_pin_attempt(device_id, location_id, at, ok)`, indexed on `(device_id, at)` and `(location_id, at)`, purged after 30 days.
- **Offline:** B9 signs in online only. An offline POS keeps whoever signed in last on that device until their token expires. Offline sign-in for a new person (a device-side verifier) is a later Android slice; it must never put the PIN key on the device.
- **Admin API** (If-Match on every PATCH, as B5):
  - `GET/POST /admin/jobs`, `GET/PATCH /admin/jobs/{id}`, `POST /{id}/archive` (refused while open assignments use it);
  - `GET/POST /admin/employees` (`?location=` filter), `GET/PATCH /admin/employees/{id}`, `POST /{id}/archive` (ends every assignment, clears the PIN, revokes sessions);
  - `POST /admin/employees/{id}/jobs`, `PATCH /admin/employees/{id}/jobs/{assignmentId}`, `POST .../{assignmentId}/end`;
  - `POST /admin/employees/{id}/pin` returns the new PIN once.
- **Data (`V19`):**
  - new `job`, `employee_job`, `staff_session(id, employee_id, device_id, token_hash, expires_at, revoked_at)`, `staff_pin_attempt`;
  - `employee` gains `merchant_id` (backfilled from its store), `app_user_id null` (unique), `pin_hmac`, `pin_key_id`, `archived_at`, `version`, with a unique index on `(merchant_id, pin_hmac)` (people with no PIN have null there, which Postgres allows many times);
  - backfill: one `job` per distinct (merchant, role, flags), named after the role with a suffix when two share a name (`Server`, `Server (2)`), `tipped` false; one assignment per existing employee at their store, paid the state's full `min_wage_cents` (never the cash wage, since tipped is a guess) and marked `wage_needs_review`;
  - in the same migration, drop and replace `enforce_tip_pool_eligibility()`, `enforce_employee_pool_eligibility()` and `enforce_location_tip_credit()` to read assignments, **before** dropping `employee.location_id`, `role`, `is_manager`, `is_supervisor`, `boh` (plpgsql would accept the drop and then fail on every write); new triggers on `job` and `employee_job`;
  - same-merchant triggers for every link, including `app_user_id`, and `audit_event_same_merchant()` now checks `actor_employee_id` too; add `WAGE_EDIT` to the `role_permission` check; `@NullMarked` on any new package.
- **Audit:** `JOB_CREATED/_CHANGED/_ARCHIVED`, `EMPLOYEE_CREATED/_CHANGED/_ARCHIVED`, `EMPLOYEE_JOB_ADDED/_CHANGED/_ENDED` (wages before and after), `EMPLOYEE_PIN_RESET` (who and when, never the PIN), `STAFF_PIN_LOCKED`, `STAFF_PIN_ALERT`. People are archived, never deleted, so audit rows keep their actor.
- **Tests:**
  - `EmployeeJobIT.onePersonTwoLocationsTwoWages`, `.otherStoresShowOnlyAsACount`, `.gmCannotAddJobAtOtherStore`, `.gmCreatesPersonOnlyWithAJobAtTheirStore`, `.wagesNeedWageEdit`, `.wageBelowStateFloorIs422`, `.ownerEquityNeedsMerchantScope`, `.endedJobKeepsHistory`, `.locationFilterOutsideScopeIs404`
  - `WageFloorIT.triggerRefusesWageUnderFloor`, `.tipCreditOffRefusedWhileCashWageAssigned`, `.jobTippedOffRefusedWhileCashWageAssigned`
  - `JobIT.onlyMerchantScopeEditsJobs`, `.archiveRefusedWhileAssigned`
  - `PinTest.pinHmacNeedsKeyAndDiffersByMerchant`, `.generatedPinIsSixDigits`
  - `PinIT.pinHashedAndUniquePerMerchant`, `.manyPeopleWithoutPin`, `.pinShownOnceNoStoreAndNeverLogged`, `.newPinRevokesSessions`, `.gmCannotResetPinOfHigherPrivilegedPerson`
  - `StaffSessionIT.signInNeedsJobAtDeviceStore`, `.validPinWrongStoreCountsAsFailure`, `.pinAttemptsLockAfterFive`, `.storeWideBurstAlertsButDoesNotLock`, `.tokenBoundToDevice`, `.revokedDeviceKillsSessions`, `.disabledUserLosesPermissions`, `.permissionsCappedToPosSafeList`, `.archivedPersonKeepsAuditRows`
  - `TipEligibilityIT.managerJobAtPoolStoreBars`, `.managerJobAtOtherStoreDoesNotBar`, `.twoJobsSameStoreManagerAndServerBars`, `.bohJobBarsAtTipCreditStore`, `.jobFlagChangeRefusedWhileInOpenPool`, `.ownerActiveMgmtChangeRefusedInOpenPool`, `.endAssignmentInOpenPoolRefused`, `.concurrentPromotionAndJoinCannotBothWin`
  - `FlywayV19IT.backfillPaysAtLeastFullMinimumWage`, `.backfillSplitsSameNamedJobs`
  - `FlywayV1IT`'s pool tests keep their assertions; only their seed helper changes (an employee now needs a job and an assignment). This is a setup change to old tests, named here so it is approved, not slipped in.
- `/security-review` on the PIN, session and lockout code before the PR.

Open questions for the owner:
1. PIN: server-made 6 digits (draft), or let staff choose 4–8 digits like Toast, accepting that "PIN taken" leaks a coworker's PIN?
2. PIN storage: keyed HMAC (draft), replacing §6's Argon2id, for the reason above?
3. A person with a manager job and a server job at the same store: barred from that store's pool on every shift (draft, safest), or only on shifts worked as a server (needs B10 time entries and legal review)?
4. Can a GM reset the PIN of a person who also works at another store? (Draft: yes, it is one PIN for the person, but only when that person holds no rights the GM lacks, as above.)
6. Sign-in by PIN alone, as now drafted (fast, like Toast), or "tap your name, then PIN", which allows a per-person lock but is slower at a rush? (Draft: PIN alone; approvals ask again with a per-person lock.)
7. New `WAGE_EDIT` permission so wages are not visible to everyone with `STAFF_MANAGE`? (Draft: yes, on OWNER, GROUP_ADMIN and GM.)
5. Migration numbers: kds-ops holds `V12`, `V13` and also `V14__kitchen_flags`, which clashes with this branch's `V14__location_group_names`. Renumber all three on kds-ops to after `V19` before it merges? (Draft: yes.)

### B9 as built (audit 2026-11-29, fixes 2026-11-30)
- Built as planned in V19; the audit found no high issues. Fixes, RED-first, in V20 and the controllers:
  - sign-in locks the device row first, so parallel wrong PINs cannot slip past the 5-try lock;
  - a new sign-in ends the same person's earlier session on that device;
  - old attempts and long-dead sessions (30 days) are purged on every attempt, not only after a good PIN;
  - triggers keep sessions and attempts inside one business (device at that store, person in that business);
  - one open assignment per person, job and store (a second is a wage change: 409);
  - archive clears the linked back-office user and writes an `EMPLOYEE_JOB_ENDED` row per job;
  - a job's default wage carries its currency (`job.currency`, API `defaultWageCurrency`); using it at a store in another currency is 422.
- Still open: `squaretoast.pin.require-key=true` must be set in production config (like MFA); `appUserId` cannot be unlinked by PATCH yet (only archive clears it); a job's default wage of 0 means a caller without WAGE_EDIT cannot add that job (the floor check refuses it, by design); kds-ops migrations must be renumbered after V20 before that branch merges.

## 16. B10 time clock and edits (approved 2026-11-30 with the drafted defaults: one Sunday workweek per business, offline punches accepted and flagged, nobody edits own time, weighted-average regular rate, state daily overtime later, flag entries open 16 hours)

Why: B9 gave us real people with jobs and wages, but nobody can clock in yet. Toast and Square both let staff clock in on the POS with their passcode and track breaks [T7][S3]. Managers can fix missed punches, with a record of who changed what. Both work out overtime across the week. Tip pools (B11) and the labor report (B16) need these hours.

- **Wage history (fixes B9):**
  - today a wage change updates `employee_job` in place, so it would reprice past weeks;
  - B10 adds `employee_job.started_at`, plus `employee_job_rate(employee_job_id, effective_from, wage_cents, tipped, overtime_exempt)`, which is append-only;
  - B9's wage and job PATCH now writes a new rate row instead of overwriting;
  - when an entry is clocked in or edited, it copies the rate in force, the job's tipped flag and the store's minimum wage onto itself. Old weeks never change when a wage changes.
- **Overtime exempt:**
  - `overtime_exempt` lives on the rate row (default false; MERCHANT scope and `WAGE_EDIT` to set it);
  - exempt people clock in, but the overtime preview skips them;
  - `is_manager` does not mean exempt.
- **Time entry:** `time_entry(id, employee_id, employee_job_id, location_id, clock_in, clock_out, source ('POS','OFFLINE','ADMIN'), device_id, device_time, received_at, needs_review, review_reason, voided_at, void_reason, version)` and a snapshot of the rate.
  - The store always comes from the device, never from the request body.
  - At most one open entry per person across the business (a partial unique index; a clash is 409, not 500).
  - Entries are never deleted. Voided ones drop out of totals.
  - Database triggers, following the V20 pattern:
    - the entry's store and person match its assignment;
    - the device is at that store;
    - everything belongs to one business;
    - clock-in lock: clocking in takes the assignment and person rows `FOR SHARE`, so it cannot race with ending a job or archiving.
- **Breaks:** `time_break(id, time_entry_id, started_at, ended_at, declared_unpaid)`. Breaks lie inside their entry and never overlap (a trigger checks).
  - The server decides pay, not the device:
    - a break of 20 minutes or less is paid work time, whatever the flag says;
    - a break is unpaid only when it lasts 30 minutes or more and is declared unpaid;
    - a break of 21 to 29 minutes sets `needs_review`.
- **Punch idempotency:** `punch(device_id, client_id, kind, body_hash, result)`, where kind is in, out, break start or break end.
  - A replay with the same id and body returns the stored result, even after a manager edit or void.
  - The same id with a different body is 409.
- **POS API** (device token plus the B9 `X-Staff-Token`):
  - `GET /device/time-clock` shows the person's status here, and which jobs they may clock in as;
  - `POST /device/time-clock/in {clientId, jobId?}`, `/out`, `/break/start` and `/break/end`. Live punches use the server's clock; `at` is ignored. `jobId` is needed only when the person has more than one job here;
  - clocking in needs an open assignment here, a live staff session, and the person not archived. No permission is needed;
  - no POS edit path in B10. `TIME_EDIT` reaches the POS through the PIN (B9 `POS_SAFE`), but B10 gives it nothing there to do.
- **Offline punches:**
  - `POST /device/time-clock/offline {clientId, employeeId, kind, deviceTime, queuedAt}` uses the device token alone, because a staff token may expire before the replay;
  - accepted only if that person had a staff session on this device covering `deviceTime` (allowing 15 minutes either side);
  - never refused for timing. A punch is stored as `source=OFFLINE` with both times. It sets `needs_review` when the gap between device and server time is over 5 minutes, when it overlaps another entry, or when it arrives out of order. A manager resolves these;
  - so the Android outbox never jams on a punch the server cannot place;
  - refused (409, final; the outbox drops it) only when there is no session for that person on that device in the window.
- **Manager edits (admin API):**
  - `GET /admin/time-entries?location=&from=&to=&employee=&needsReview=` needs `TIME_EDIT` or `REPORTS_LABOR` at that store. Wages show only with `WAGE_EDIT`;
  - `POST /admin/time-entries` adds a missed shift, `PATCH /{id}` (If-Match) changes it, and `POST /{id}/void` voids it. Each needs `TIME_EDIT` at the entry's store, at both stores for a move, and a `reason` of 1 to 200 characters;
  - every change is audited with before, after and the reason;
  - nobody edits their own time. "Self" means the editor's linked person (`employee.app_user_id`). That covers adding for yourself, and moving an entry to or from yourself;
  - you may not edit someone whose linked user holds rights you lack at that store (the §6 rule, as in B9's PIN reset);
  - an entry may only point at an assignment that was open on that day and at a store in the editor's scope;
  - **pay period lock:** a `merchant.time_locked_through` date (MERCHANT scope, audited). Entries on or before it are 409. B11 will also lock closed tip-pool windows.
- **Ending a job or archiving while clocked in** is refused (409). A manager closes the open entry first (PATCH with a reason). A silent auto clock-out would make up a time.
- **Forgotten clock-outs:** an entry open over 16 hours sets `needs_review` and shows on the manager's list. The week preview refuses (409) while an entry in the week is still open.
- **Workweek and overtime:**
  - `merchant.timezone` is new, required, and set by the B10 migration from the business's stores. If they disagree, the migration fails and asks.
  - `merchant.workweek_start_dow` defaults to Sunday. Changing either needs MERCHANT scope, is audited, and takes effect only from the next week start (`workweek_effective_from`). Then past weeks never move, and the week cannot be shifted to dodge overtime.
  - Weeks run from local midnight to local midnight, but hours are worked out from real elapsed time. A DST week has 167 or 169 hours.
  - An entry that spans a week boundary is split there.
  - Weekly overtime is the hours over 40 in the week, across all stores and jobs of the business.
  - Time is kept in seconds and rounded once, on the final cents. `OvertimeCalculator` takes seconds instead of `hoursX100`, with tests changed first.
  - **Regular rate:**
    - for each rate row worked in the week, take the wage, or for a tipped row the full minimum wage of that entry's own store;
    - weight these by the seconds worked;
    - the overtime premium is 0.5 × the regular rate × overtime hours, rounded up once in the worker's favour;
    - it lives in a new `RegularRateCalculator` in `domain/labor`;
    - bonuses, shift differentials and paid-out service charges are not modelled yet, so the preview says "excludes bonuses and service charges".
  - Preview: `GET /admin/labor/week?location=&weekStart=`. Hours need `REPORTS_LABOR`, pay needs `WAGE_EDIT`.
- **Not in B10:** state daily overtime (CA, AK, NV, CO), meal and rest-break premiums, split-shift and spread-of-hours pay, bonuses in the regular rate, schedules, auto clock-out, geofencing, payroll export. These are listed in §2 as gaps.

**Tests (RED first):**
- `TimeClockIT`:
  - `punchInTwiceIsIdempotentByClientId`;
  - `sameClientIdDifferentBodyIs409`;
  - `parallelClockInsGiveOne201AndOne409`;
  - `cannotBeClockedInAtTwoStores`;
  - `needsJobWhenPersonHasSeveral`;
  - `noJobHereOrArchivedOrOtherDeviceTokenRefused`;
  - `liveAtIgnored`;
  - `endingJobWhileClockedInRefused`.
- `OfflinePunchIT`:
  - `replayAfterStaffTokenExpiryAccepted`;
  - `noSessionInWindowRefused`;
  - `outOfOrderAndOverlapFlaggedNotRefused`;
  - `replayAfterVoidReturnsStoredResult`.
- `BreakIT`:
  - `twentyMinuteBreakIsPaidWhateverTheFlag`;
  - `thirtyMinuteDeclaredBreakUnpaid`;
  - `twentyFiveMinuteBreakNeedsReview`;
  - `breakOutsideEntryOrOverlappingRefused`.
- `TimeEditIT`:
  - `editRequiresTimeEditAndIsAudited`;
  - `cannotEditOwnTimeOrRepointToSelf`;
  - `cannotEditSomeoneWithMoreRights`;
  - `reasonRequired`;
  - `lockedPeriodIs409`;
  - `voidKeepsRowAndDropsFromTotals`;
  - `wagesHiddenWithoutWageEdit`;
  - `otherStoreEntryIs404`;
  - `crossMerchantRowsRefusedByTrigger`.
- `OvertimeIT`:
  - `workweekOvertimeOnFullMinimumWageNotCashWage`;
  - `hoursAtTwoStoresAddUp`;
  - `twoStatesUseEachStoresMinimum`;
  - `wageChangeDoesNotRepriceOldWeek`;
  - `entrySpanningWeekBoundaryIsSplit`;
  - `springForwardAndFallBackWeeks`;
  - `exemptPersonSkipped`;
  - `openEntryBlocksPreview`.
- `RegularRateCalculatorTest`:
  - `blendedRateAcrossTwoJobs`;
  - `oneJobTwoWagesInAWeek`;
  - `tippedRowCountsAtFullMinimum`;
  - `oneSecondOverFortyHours`;
  - `roundsUpOnceInWorkersFavour`.

**Open questions for the owner:**
1. Workweek: one per business, starting Sunday at midnight in the business's time zone (draft)? Or one per store?
2. Offline punches: accept them and flag the odd ones for a manager (draft)? Or have a manager approve every offline punch?
3. No one edits their own time, owners included (draft)? Or let owners edit their own?
4. Weighted-average regular rate for people with several jobs (draft; this is what the FLSA requires by default)?
5. Is state daily overtime (CA and others) needed before launch, or can it be a later slice? Toast supports it, so it is a parity gap.
6. Flag entries left open for 16 hours (draft)? Or use a different limit?

### B10 as built (audit and security review 2026-11-30)
- Built in three steps, each with its tests committed first:
  - B10a: `RegularRateCalculator`;
  - B10b: V21, the POS clock, breaks, wage history and offline punches;
  - B10c: manager edits, the lock, the punch review list and the week preview.
  - V22 and the audit fixes followed.
- Audit fixes:
  - offline punches respect the pay-period lock;
  - an offline punch held more than 12 hours is flagged (device times are the client's word, the age is the server's);
  - a backdated offline IN that would run across a closed entry is kept for review;
  - a clock-out of an entry that started in a locked period is allowed but flagged;
  - the database refuses an open entry on an ended job or for an archived person;
  - punch ids include the person;
  - a tipped worker paid at or above the minimum takes no tip credit (their wage is the regular rate);
  - the week has one currency (422 if mixed) and returns it;
  - the entry list filters by `employee` and `needsReview`;
  - edits lock the person before the entry, the same order punches use, so the two never deadlock.
- Security review: nothing at 8 or above. Two offline-punch candidates scored 3/10. Offline punches use the device token alone, by design, so the trust rests on the enrolled device.
- Differences from the plan:
  - `OvertimeCalculator` is unchanged. `RegularRateCalculator` works in seconds and covers both one job and many.
  - A manager may add a shift before the assignment's `started_at`. A new hire's missed first shift would otherwise be impossible to add. The rate used is the latest one when no rate was in force yet.
  - Breaks are made on the POS only. There is no admin break editing yet.
  - The timezone and workweek-day change endpoint and `workweek_effective_from` are not built. Until they are, only the migration sets them, so they cannot be shifted to dodge overtime.
  - Moving an entry to another store is not supported. Changing the job stays at the same store.
- Still open:
  - a live replay after the staff token expires gets 401, not the stored result;
  - no database exclusion constraint on overlapping entries (it would need `btree_gist`); the API checks overlap;
  - `merchant.timezone` defaults to New York for a business with no stores;
  - a PATCH re-snapshots the current state minimum wage;
  - a partly exempt week reports `exempt` as true, and its overtime covers only non-exempt time;
  - the week shows total hours across all of a person's stores, including stores the caller cannot see (pay is hidden unless the caller has WAGE_EDIT at each).

## 17. B11 tip pools: policy, preview and close (approved 2026-12-01 with the drafted defaults: daily pool with hours split at midnight, managers never contribute, no card-fee deduction until B17, adjustment pools reuse frozen weights)

Why: B10 gives real hours, and the FLSA pool rules already live in the database (V1–V3, V19), but nothing builds a pool. Toast Tips Manager pools tips by hours or job points and shows a preview before payout [T9][T10]. B11 lets a manager set a store's pool rule, preview the split, and close a day so the shares become frozen payroll history.

- **One business day, one rule:** a day is local midnight to local midnight in the store's `location.timezone` (real elapsed time, so DST days have 23 or 25 hours).
  - **Tips:** every tip on a `SUCCEEDED` payment (card and cash) whose order's day is `coalesce(sold_on, local date of opened_at)` (the same rule tax uses in `CheckBalance`; guest and QR orders have no `sold_on`). PENDING, FAILED, CANCELED and REFUNDED are left out.
  - **Hours:** paid seconds (B10 break rules) of non-voided entries, clipped to that day. A 23:00–02:00 shift counts one hour to the first day and two to the next, matching where its after-midnight tips land.
  - Orders and payments do not record a server, so tips cannot be traced to a person yet. Tip sharing by server waits until orders carry one.
- **Policy:** `tip_policy(id, location_id, basis ('HOURS','POINTS'), created_by, created_at)`, append-only, the newest row per store is in force; `tip_policy_job(policy_id, job_id, points)` lists the jobs that receive.
  - `PUT /admin/tip-policy?location=` needs `TIPS_MANAGE` at the store and is audited.
  - 422 for a manager or supervisor job. At a tip-credit store, 422 for a BOH job or a job not marked `tipped` (FLSA 203(m)(2)(A): only customarily tipped staff).
  - Points must be 1..1000; HOURS ignores them.
- **Members and weights:** everyone with hours that day on a receiving job. Weight is seconds, times points for POINTS.
  - Barred people are skipped and listed with the reason. The V19 rule bars a person by any open job at the store, so someone who is both server and shift lead is left out entirely; the preview says so. The 20% active owner rule stays on the person.
  - V19 judges "works here" on jobs open now, so a person who left after the day could never be added. V23 changes it to jobs open on the pool's date (with its own trigger test).
- **Card fee: not deducted in B11.** The only fee recorded today is our application fee, which is not the merchant's real processing cost, so deducting it could take more than the exact share CLAUDE.md 5 allows. Deduction comes after B17 records the processor fee, through `TipFeeCalculator` (charged total = `amount_cents`, which includes the tip; CA, ME, MA, DE always blocked).
- **Split:** `TipDistributor` (largest remainder, sums to the cent, ties by id).
- **Preview and close:**
  - `GET /admin/tip-pools/preview?location=&date=` needs `TIPS_MANAGE` or `REPORTS_LABOR`. It returns tips, members, seconds, weights, shares, skipped people and warnings.
  - `POST /admin/tip-pools/close {location, date, policyId}` needs `TIPS_MANAGE`, runs the same code, stores it and sets `closed_at`. Audited. A `policyId` that is no longer current is 409, so the close matches what was previewed.
  - Close takes a lock on a `tip_pool_day(location_id, business_date)` row first and reads payments and entries in the same transaction. Two closes, or a close and a late tip or a time edit, never interleave.
  - Close is 409 while the day has not ended, an entry touching the day is open or `needs_review`, an unplaced offline punch from that day is unresolved, or no member has a weight.
  - Stored: `tip_pool` gains `merchant_id, policy_id, business_date, seq, tips_cents, currency, closed_by`, unique `(location_id, business_date, seq)`; `tip_pool_member` gains `seconds, weight, share_cents`; `tip_pool_payment(pool_id, payment_id, tip_cents)` snapshots each tip, so no tip is pooled twice.
  - One currency per pool (the store's); a payment in another currency is 409.
- **After close:**
  - **Late tips** (tip adjust, a Bluetooth reader syncing late) and **refunds** go into an adjustment pool for the same day (`seq` 2, 3...) when a manager closes it. It reuses the first pool's frozen members, weights and policy, never today's. A refunded tip is a signed negative row; a negative adjustment is shown, carried as a correction, never clawed back from paid shares.
  - **Time edits** to an entry touching a closed day (or moving a clock-in into or out of it) are 409, checked under the same day lock, in B10's person-then-entry order.
  - **Offline punches** that land in a closed day are kept and flagged, not applied (B10's "kept, not applied" rule), so the outbox never jams.
  - `GET /admin/tip-pools?location=&from=&to=` lists pools with shares.
- **Not in B11:** card-fee deduction (B17), per-server tip-outs, service-period or per-shift pools, managers contributing, cash tips declared outside a payment, payroll export.

**Defaults for the owner to approve:**
1. One pool per store per calendar day, hours clipped at midnight (service periods later).
2. Managers never contribute in v1, since tips are not tied to a person.
3. No card-fee deduction until B17 records the real processor fee.
4. Late tips and refunds go into a manager-closed adjustment pool that reuses the first pool's weights.

**Tests (RED first), migration V23:**
- `TipPolicyIT`: `managerOrSupervisorJobRefused`, `bohOrUntippedJobRefusedAtTipCreditStore`, `needsTipsManageAtStore`, `policyChangeIsNewRowAndAudited`.
- `TipPoolIT`: `previewMatchesCloseToTheCent`, `hoursAndPointsWeights`, `midnightShiftSplitsAcrossDays`, `dstDayHas23Hours`, `guestOrderTipsCounted`, `refundedAndPendingTipsLeftOut`, `voidedEntryAndZeroWeightLeftOut`, `ownerSupervisorAndServerShiftLeadSkippedWithReason`, `personWhoLeftAfterTheDayIsStillPaid`, `closeRefusedWhileEntryOpenOrNeedsReview`, `stalePolicyIdRefused`, `parallelClosesGiveOne`, `closedPoolIsFrozen`, `lateTipGoesToAdjustmentPoolWithFrozenWeights`, `refundAfterCloseIsNegativeAdjustment`, `tipNeverPooledTwice`, `timeEditOnClosedDayRefused`, `offlinePunchInClosedDayKeptNotApplied`, `otherMerchantStoreIs404`.
- `FlywayV23IT`: `poolMemberJudgedOnJobsOpenOnTheDate`.

### B11 as built (audit and security review 2026-12-01)
- Built in three steps, each with its tests committed first: B11a (V23, the tip policy API, pool eligibility judged on the jobs held during the pool's period), B11b (V24, preview, close and list), B11c (V25, adjustment pools, refunds, closed days locked). Audit fixes followed.
- Audit fixes:
  - close locks the would-be members' person rows before the store's day, the same order time edits and punches take, so the two never deadlock (a race test gave 500s before);
  - a tip raised or cut after close goes into the adjustment pool as the difference; a payment's pooled amount is its pooled rows less its refund rows;
  - a member barred by FLSA since the close is skipped in the adjustment and the rest share their part;
  - a shift ending exactly at midnight does not touch the next day;
  - the newest policy is the last committed (`clock_timestamp()` after the store lock).
- Security review: no findings at 8 or above.
- Differences from the plan:
  - The pool day uses the store's time zone, not the business's.
  - V24 also counts a job as held during a period when it has worked time then, so a new hire's missed first shift added before the job's start is still paid.
  - Tip-pool tests live in `TipPolicyIT`, `TipPoolIT`, `TipAfterCloseIT` and `TipEligibilityIT` (the planned `FlywayV23IT` checks are in `TipEligibilityIT`).
  - `PaidTime` now holds B10's break rules for both the time list and tip pools.
- Still open:
  - an offline claim payment counts only once its order has synced (it then arrives as a late tip);
  - a policy that names a job a later store change makes invalid (for example, the store starts taking a tip credit) makes preview and close 409 until the rule is set again;
  - `GET /admin/tip-pools` takes any date range;
  - the database does not refuse an untipped job in a pool at a tip-credit store; the API does.

## 18. B12 discounts and comps (approved 2026-12-01 with the drafted defaults: live when saved, comps need a manager, discounts lower tax, manual only, none after a payment, approval discounts online only)

Why: no discount table exists, so a server cannot take 20% off for a regular or comp a burnt steak, and B14 cannot report net sales (gross − discounts − comps − voids, Square's definition [S4]). Square runs time- and item-scoped discount rules [S6]; Toast gates manager discounts by permission [T8] but cannot show who approved them [T14]. B12 records the applier and the approver on every discount.

- **Discount rules (admin):** `discount(id, merchant_id, owner_scope_kind, owner_scope_id, name, kind, pct_ppm, amount_cents, max_pct_ppm, max_amount_cents, applies_to ('CHECK','ITEM'), comp, needs_approval, schedule, archived_at, version)`.
  - `kind`: `PCT` (fixed percent, ppm), `AMOUNT` (fixed cents), `OPEN_PCT` / `OPEN_AMOUNT` (the server types the value, capped by `max_*`).
  - `discount_item(discount_id, catalog_item_id)` limits an ITEM discount to those items; none listed means any item.
  - `comp` is a 100% ITEM discount that always needs approval and a reason. Reports keep comps apart from discounts.
  - `schedule`: days of week plus a local start and end time in the store's time zone (an end before the start crosses midnight); empty means any time. Checked when applied, never later.
  - Scoped like catalog items (merchant, group or store; B5's visibility rules). Live when saved, no publish step.
  - `GET/POST/PATCH /admin/discounts`, `POST /{id}/archive`: `MENU_EDIT` at the owner scope, If-Match, audited (`DISCOUNT_CHANGED`).
  - `GET /api/v1/device/discounts` gives the POS the rules visible at its store.
- **Applying (POS, staff session required):** `POST /api/v1/device/orders/{orderId}/discounts {discountId, lineId?, value?, reason?, approverId?, approverPin?}`; `DELETE .../discounts/{id}` removes one (kept as a row with `removed_at/removed_by`).
  - Stored: `order_discount(id, order_id, line_id, discount_id, name_snapshot, kind, pct_ppm, amount_cents, comp, reason, applied_by, approved_by, applied_at, removed_at, removed_by)`. The value is frozen when applied; later rule edits never change an order.
  - Approval: if the rule needs it, or it is a comp, and the signed-in person lacks `DISCOUNT_APPLY_MANAGER`, the request names an approver and their PIN. The approver must have that permission at the store now (B9 resolver). 5 wrong PINs for one approver within 15 minutes lock their approvals for 15 minutes (429), audited.
  - 409 once the order has any payment that is not FAILED or CANCELED (after that it is a refund, B13). 409 outside the schedule, for an archived rule, or for an item the rule does not cover.
  - Audit `DISCOUNT_APPLIED` / `DISCOUNT_REMOVED` with applier, approver, reason and cents.
- **Math (domain `DiscountCalculator`, pure, unit-tested):**
  - Line amount = qty × (unit price + modifier deltas), as `CheckBalance` does today.
  - Percent: `amount × ppm / 1,000,000`, rounded half-up to the cent. Item discounts first, then check discounts on what is left.
  - A check discount is spread over the lines by `SplitAllocator` (pro rata), so each tax category and each split check gets its exact share.
  - Never more than the line or the check; never negative; stacked discounts stop at zero.
  - `CheckBalance` subtracts discounts before tax: discounts lower the taxable base. Percentage service charges use the discounted subtotal. Tips are untouched and stay non-taxable.
  - The balance gains `discountCents` and `compCents`; tip suggestions on the POS stay on the pre-discount subtotal (Android follow-up).
- **Offline:** discounts that need no approval also go through the outbox as a `DISCOUNT_APPLIED` mutation; the server re-checks the rule and the schedule at the mutation's client time, but only when that time is after the order opened and not after the server received it (else server time), and a refusal is a normal conflict. Approval discounts and comps need a connection (a PIN cannot be checked offline).
- **Not in B12:** automatic discounts (happy hour applied without a tap), promo codes and QR guest discounts, BOGO and combo rules, loyalty (guest plan G17), refunds after payment (B13), reports (B14/B15), the Android screens (POS UI slice).

**Defaults for the owner to approve:**
1. Discounts are live when saved, scoped like catalog items (no publish step).
2. A comp is a 100% item discount with a reason and always needs a manager.
3. Discounts lower the taxable amount; percentage service charges use the discounted subtotal.
4. Manual only in v1: no automatic happy hour, no promo codes.
5. No new discount once the order has a payment.
6. Manager-approved discounts and comps need a connection; plain ones work offline.

**Tests (RED first), migration V26 (B12a) and V27 (B12b), in three steps:**
- B12a rules: `DiscountRuleIT`: `needsMenuEditAtScope`, `openKindNeedsCap`, `compIsItemOnlyAndNeedsApproval`, `editIsAuditedAndNeedsIfMatch`, `otherMerchantIs404`, `deviceSeesOnlyRulesVisibleAtItsStore`.
- B12a math: `DiscountCalculatorTest`: `pctUsesPpmAndRoundsHalfUpToCent`, `neverExceedsLineOrCheck`, `itemDiscountsBeforeCheckDiscounts`, `checkDiscountSpreadsToTheCent`, `stackedDiscountsStopAtZero`, `scheduleUsesStoreTimezoneAndCrossesMidnight`.
- B12b apply: `OrderDiscountIT`: `needsStaffSession`, `managerDiscountNeedsApproverWithPermission`, `wrongApproverPinLocksAfterFive`, `outsideScheduleOrArchivedRefused`, `refusedOnceOrderHasPayment`, `valueFrozenWhenRuleChanges`, `removeKeepsRowAndIsAudited`; `TaxDiscountIT`: `discountReducesTaxableBaseTipsStayNonTaxable`, `splitChecksShareCheckDiscountToTheCent`, `serviceChargeOnDiscountedSubtotal`.
- B12c offline: `OfflineDiscountIT`: `plainDiscountAppliesThroughOutbox`, `approvalDiscountRefusedOffline`, `scheduleJudgedAtClientTime`, `replayIsIdempotent`.

### B12 as built (audit and security review 2026-12-01)
- Built in three steps, each with its tests committed first: B12a (V26, rules API, `GET /device/discounts`, domain `DiscountCalculator` and `DiscountSchedule`), B12b (V27, apply and remove on the POS, bill math), B12c (V28, offline discounts). Audit fixes followed.
- Audit fixes:
  - the approver lock lasts 15 minutes from the fifth wrong PIN (it was a sliding window that could end after a minute);
  - a fixed charge (a delivery fee) stays when discounts and comps take every line; it follows the undiscounted shares;
  - applying or removing a discount takes the same payment advisory lock per check as a payment start or an offline claim, then the check rows, so a claim cannot slip in beside a discount.
- Security review: no findings at 8 or above.
- Differences from the plan:
  - Offline discounts use their own endpoint, `POST /device/orders/{id}/discounts/offline` with a POS `clientId` (like B10's offline punches), not a `/sync/mutations` type. 404 means the order has not synced yet (retry); 409 is final.
  - The signed-in person offline is proven by a staff session on that POS around `appliedAt` (5 minutes of slack), as B10 does.
  - The bill shows `discountCents` and `compCents` apart; `subtotalCents` stays before discounts. A check discount is worked out on the whole order and each split check takes its share of every line's net, so tax and comps split to the cent.
  - A manager applying a rule that needs approval is recorded as their own approver (`approved_by` = themself). Nobody approves their own request through the PIN path.
  - Approver PIN attempts live in `staff_approval_attempt`, keyed by the approver, purged after 30 days. A lock writes `STAFF_APPROVAL_LOCKED`.
  - The planned `TaxDiscountIT` and `OfflineDiscountIT` tests live in `OrderDiscountIT`, one database container instead of three (memory).
  - `AdminAccess.posPermissions` now holds the POS permission rule for both sign-in and approvals.
- Still open:
  - offline, the POS's clock is believed between the order's opening and now, so a scheduled (happy-hour) discount can be claimed for any moment the order was open and the person signed in;
  - per-check service-charge shares are each rounded on their own, so across split checks they may differ from the order's charge by a cent (as before B12);
  - tip suggestions on the POS should stay on the pre-discount subtotal (Android follow-up);
  - the Android screens for discounts and comps, and the reports (B14, B15).

## 19. B13 voids with reason and approver (approved 2026-12-01 with the drafted defaults, relayed by Session Manager: voids before payment only, approval once sent, "was it made?" decides restock, free-text reason, no un-void, unsent voids offline)

Why: today an order is placed and committed whole, and nothing can take a line back off it. A server who rings the wrong steak, or a guest who leaves before the food comes, leaves a bill that is wrong and stock that is short. B14 also needs voids to report net sales (gross − discounts − comps − voids [S4]). Toast and Square both void lines with a reason and gate it by permission [T8]; Toast cannot show who approved [T14]. B13 records the person, the approver, the reason and whether the food was made.

- **What a void is:** taking some or all of a line's quantity off an order **before any payment**. After a payment it is a refund: a separate slice (B13r, see "Not in B13"), because it moves money through Stripe.
- **Stored:** `order_line_void(id, order_id, line_id, qty, reason, was_made, voided_by, approved_by, voided_at)`, V29.
  - `qty` ≥ 1, and the line's voided total never exceeds its `qty` (checked under the order row lock, and by a trigger).
  - Rows are never changed or deleted (trigger, like `order_discount`). An un-void is not offered in v1: ring the item on a new order.
  - A line's live quantity = `qty` − its voids. `order_line` itself never changes, so the kitchen and audit history stay true.
  - `orders.status = 'VOID'` when every line is fully voided; its guest checks become `VOID` too. B13 is the first code to write these values, so `PaymentService` must also refuse to start a payment on a `VOID` check.
  - **Stock snapshot (new):** commit stores no per-line record today; it works stock out from the current recipe (`inventory_consumption`), which may change later. V29 adds `order_line_consumption(line_id, inventory_item_id, qty_per_unit)`, written at commit for the item and its modifiers. A restock uses this snapshot, never the live recipe.
- **Endpoints (POS, staff session required):**
  - `POST /api/v1/device/orders/{orderId}/lines/{lineId}/void {qty, reason, wasMade?, approverId?, approverPin?}`.
  - `POST /api/v1/device/orders/{orderId}/void {reason, made: [lineId...], approverId?, approverPin?}` voids every live line in one step; `made` lists the sent lines that were cooked (courses can differ).
  - `reason` is 1 to 200 characters, always required.
- **"Sent" means the course has ever fired:** a course can be fired and then unfired back to `HOLD`, so the test is any `FIRE` row in `course_transition`, not the course's current state. The void locks the course rows `for update`, so a fire cannot race it.
- **When approval is needed:**
  - A line whose course was never sent: no approval, no `wasMade`; any signed-in person may void.
  - A sent line: the person needs `VOID` at the store, or names an approver who has it now and types their PIN. Same PIN check, lock and `staff_approval_attempt` rows as B12 (5 wrong in 15 minutes locks that approver's approvals for 15 minutes, shared with discount approvals). `wasMade` is required.
  - A person with `VOID` is recorded as their own approver, as in B12.
  - The B12 approval, order lock and payment check move out of `OrderDiscountsController` into a shared component that takes the needed permission, used by discounts and voids.
- **Stock (atomic, in the same transaction, only for `COMMITTED` orders):**
  - A guest QR order still waiting for staff (`OPEN`) has taken no stock, so voiding it restocks nothing.
  - Not made (never sent, or `wasMade = false`): the voided quantity × `order_line_consumption` goes back to `on_hand` for tracked items, in inventory-id order (the commit's lock order). If that lifts an item off 86, the same availability SSE event as commit goes out after the transaction.
  - Made (`wasMade = true`): stock stays taken; the row is the waste record for reports.
  - Manually 86ed items stay 86ed.
- **Bill math:** `CheckBalance` uses the live quantity (a void-sum subquery, so the modifier join is not multiplied). Discounts are worked out again on what is left (an item discount on a fully voided line becomes 0; a comp on it goes with it). Tax and percentage service charges follow. Split checks take their share of the live amount, as in B12. The bill (`CheckBills`) and the guest page show live quantities too.
- **Kitchen:** `KdsTickets` uses live quantities and drops lines at 0; a course with no live lines leaves the board. The same course SSE event goes out within the 100 ms target; an empty ticket tells the KDS to remove it (web KDS change, kds-ops branch).
- **Refused:**
  - 409 once the order has any payment that is not FAILED or CANCELED, or an offline claim (same check and lock order as B12: order row, payment advisory lock per check, check rows).
  - 409 for more than the live quantity, or a closed or voided order.
  - 404 for a line not on the order, or another store's order.
- **Audit:** `LINE_VOIDED` and `ORDER_VOIDED` with person, approver, reason, quantity, cents taken off, and `wasMade`.
- **Offline (B13c):** voids before the kitchen send also go through an offline endpoint with a POS `clientId` (like B12c), idempotent by (device, client id, body hash), V30. The person is proven by a staff session on that POS around the void's time. If the server shows the course has fired (it may have synced first), the offline void is refused with 409 and the POS asks for a manager. Voids after the send need a connection (a PIN cannot be checked offline); the POS falls back to "ask a manager when back online".
- **Not in B13:** refunds after payment (B13r: Stripe refund of a whole or part payment, tip refund rules, tip pool adjustment already handled by B11c), un-void, void reason lists set by the owner, reports (B14/B15), the Android screens (POS UI slice).

**Defaults for the owner to approve:**
1. A void is only before payment; refunds are their own slice after B13.
2. Before the kitchen send anyone signed in may void; after it, a person with `VOID` or their PIN approval.
3. After the send the POS asks "was it made?": made keeps stock taken (waste), not made puts it back.
4. A free-text reason (1 to 200 characters) for every void; no owner-set reason list in v1.
5. No un-void in v1.
6. Voids before the send work offline; voids after it need a connection.

**Tests (RED first), migrations V29 (B13a/b) and V30 (B13c):**
- B13a line void: `VoidIT`: `needsStaffSession`, `voidBeforeSendNeedsNoApprover`, `voidAfterKitchenSendNeedsApprover`, `wrongApproverPinSharesTheB12Lock`, `cannotVoidMoreThanLiveQty`, `unfiredCourseStillCountsAsSent`, `voidRestoresInventoryAtomically`, `restockUsesCommitSnapshotNotEditedRecipe`, `guestOrderNotYetAcceptedRestocksNothing`, `madeVoidKeepsStockTaken`, `refusedOnceOrderHasPaymentOrClaim`, `voidWritesAuditWithReason`, `rowsAreNeverChangedOrDeleted`, `otherStoreOrderIs404`.
- B13b order void and bill: `VoidIT` (same container): `orderVoidVoidsEveryLineAndChecks`, `orderVoidTakesMadePerLine`, `paymentOnVoidCheckRefused`, `billUsesLiveQtyAndRecomputesDiscounts`, `splitChecksShareVoidToTheCent`, `kdsTicketDropsVoidedLine`, `restockLifts86AndBroadcasts`.
- B13c offline: `VoidIT`: `voidBeforeSendAppliesOffline`, `voidAfterSendRefusedOffline`, `offlineVoidRefusedOnceServerSeesFire`, `replayIsIdempotent`.

### B13 as built (audit and security review 2026-12-02)
- Built in two steps, each with its tests committed first: B13a/b (V29: line and order voids, approval, restock, live qty on bills, KDS and the guest view) and B13c (V30: offline voids). Audit fixes followed.
- Audit fixes:
  - a void made before a guest order is accepted lowers what the commit takes, and a line voided away is not committed at all (before, the commit took the full qty and nothing ever gave it back);
  - restock is gathered for the whole request and applied once in ascending inventory id, as a commit takes stock, so a whole-order void and a commit cannot deadlock;
  - an item discount on a line with nothing live left is refused with 409;
  - an offline void's audit entry keeps the POS's `clientId` and `voidedAt`.
- Security review: one finding at 8 (the commit stock leak above), fixed. Nothing else at 8 or above.
- Differences from the plan:
  - The offline endpoint is `POST /device/orders/{orderId}/lines/{lineId}/void/offline {clientId, employeeId, qty, reason, voidedAt}`. 404 means the order has not synced yet; 409 is final (no session on this POS at `voidedAt`, the course has fired, or not enough left).
  - The order and check locks, "no money moved yet" and the approver PIN check moved from the discounts controller to a shared `OrderGuard`; the PIN lock is the same 5-in-15-minutes per approver, whatever they approve.
  - On a sent line, someone without VOID who names no approver gets `APPROVAL_REQUIRED` (403) before "was it made?" is asked; with an approver, the answer is checked before the PIN, so a missing answer never uses up a PIN attempt.
  - A whole-order void takes `made` (the sent lines that were made); it is required when any line was sent and may list only sent lines.
  - A line with nothing live left drops off the bill, the KDS ticket and the guest view; a course with no live lines leaves the KDS board, and its emptied ticket is broadcast once so screens remove it.
  - The void test's split-check setup writes both halves in one statement, as the whole-line allocation check is deferred to commit.
  - A course on a VOID order cannot change state: KDS gets 409 `ORDER_VOIDED`, and a POS sync is refused with the same reason (`courseOnVoidedOrderCannotFire`).
- Still open:
  - the offline endpoint trusts the POS's `employeeId` and `voidedAt` within a staff session on that device (as B10 and B12c do);
  - the Android void screens and the void reports (B14, B15).

## 20. B14 sales summary and rollup (approved by the owner 2026-12-02 with the drafted defaults)

Why: B12 and B13 now record discounts, comps and voids, but an owner still cannot see what a store sold yesterday. Toast and Square both lead with a sales summary: gross, discounts, comps, voids, net, tax, tips, by day and across stores [T13][S4]. Square puts restaurant reports behind a paid plan [S4]; ours are free. B14 is the first report and sets the rules B15–B18 reuse: business date, scope, rollup and money math.

- **What exists today (checked in the code):**
  - Orders go `OPEN` (guest QR waiting) → `COMMITTED` → `VOID`. Nothing sets `CLOSED`, and nothing sets a check to `PAID`; "paid" is only the sum of payments.
  - `orders.sold_on` is the POS's local sale date (null for guest orders and old rows, which use the local date of `opened_at`). `CheckBalance` and the tip pools already use `coalesce(sold_on, local date of opened_at)`.
  - `CheckBalance.owed()` (package-private in `payment`) does the bill math per check: live quantities, discounts and comps worked out again after voids (domain `DiscountCalculator`), service charges, tax (domain `TaxEngine`). It costs about 10 queries per check, and a part of a line no check has claimed yet belongs to no check, so summing checks can miss money.
  - `payment.amount_cents` **includes** the tip (`tip_cents` is the tip part). A payment points at `check_id` or, for an offline claim, `claim_check_id` (exactly one). `REFUNDED` exists but nothing sets it; tip refunds live only in `tip_pool_refund` (B11c).
  - An order voided while still `OPEN` (a guest order never accepted) also becomes `VOID`, with `committed_at` null.
  - The `seat` table exists, but lines need not name a seat, so seat counts are unreliable.
  - `location.currency` is per store. `AdminAccess.requireAtLocation` gives 404 for another merchant's store and 403 for a missing permission.
  - No migration numbers are free for the back office (V29–V30 used; V31–V37 belong to kds-ops), so B14 must need none.
- **Endpoint:** `GET /api/v1/admin/reports/sales?locations=a,b&from=2026-12-01&to=2026-12-07`
  - Admin session only. Every listed store is checked with `requireAtLocation(REPORTS_SALES)` before anything is read: another merchant's store is 404, a store without the permission is 403 for the whole request (never quietly filtered).
  - `from`/`to` are business dates, both included, at most 92 days.
  - Returns one row per store per day, one total per store, and a rollup total.
- **Business date:** `coalesce(sold_on, local date of opened_at)` in each store's own time zone, the same rule as tax and tip pools. No late-night cutoff hour in v1 (a 1 a.m. sale belongs to the new day), as today's tax already does.
- **Which orders count:** orders that were accepted (`committed_at is not null`), whether now `COMMITTED` or `VOID`. A guest order never accepted is not a sale, even once voided. A fully voided order adds the same cents to gross and to voids, so its net is 0.
- **Bill math, shared not copied:** a new public `payment.OrderTotals` works out one order's subtotal, discounts, comps, service charges and tax on the **whole order** (so unclaimed parts of split lines still count), with the same domain `DiscountCalculator` and `TaxEngine` calls `CheckBalance` makes. `CheckBalance` is changed to take its order-level figures from `OrderTotals` and then split them, so the report and the bill cannot drift. It loads all orders in the range in a few batched queries (lines with summed options, voids, discounts, charges, tax rules), never one query per check or line.
- **The numbers (all `long` cents, per store per day):**
  - `gross` = every line's ordered quantity × (unit price + its options' deltas, summed in a subquery so the join does not multiply), before voids and discounts.
  - `voids` = voided quantity × the same unit price. `voidsMade` is the part that was cooked (waste), shown apart.
  - `discounts`, `comps`, `serviceCharges` and `tax` come from `OrderTotals`, which works on live quantities after voids.
  - `net = gross − voids − discounts − comps` (Square's definition [S4]). Tax, service charges and tips are not in net.
  - Payments are joined by `coalesce(check_id, claim_check_id)`. `SUCCEEDED` only: `collected` = sum of `amount_cents`, split into `tips` (`tip_cents`) and `tendered` (`amount_cents − tip_cents`), by method (card present, QR, cash, offline reader). `pendingClaims` = `PENDING`/`REQUIRES_ACTION` payments with a `claim_check_id`, shown apart. `REFUNDED` is left out, and tips are not lowered by `tip_pool_refund` (B16/B13r).
  - `orders` and `avgOrder = net ÷ orders` (rounded half up to the cent, 0 when no orders). No guest count in v1 (seats are optional on lines).
- **Rollup:** stores are added together only when they share a currency. A request that mixes currencies returns per-store results and one rollup per currency, never a converted total.
- **Speed:** worked out when asked, from the order tables (no stored read model, so no migration), with the batched loads above. If a 92-day, many-store request proves slow, a nightly read model comes later with its own migration number.
- **Audit:** reading a report is not audited (it changes nothing); the admin request log already has it.
- **Tests (`SalesReportIT`, RED first):**
  - `netEqualsGrossMinusDiscountsCompsVoids`: an order with a discount, a comp, a void before send and a made void after send.
  - `matchesCheckBalanceToTheCent`: a fully split order with a percentage discount and a service charge; the report's tax and discounts equal the two checks' `owed()` summed.
  - `unclaimedSplitPartStillCounts`: a line only half claimed by a check still reports its whole amount and tax.
  - `rejectedGuestOrderIsNotASale`: a guest order voided before acceptance is in neither gross nor voids.
  - The existing `CheckPaymentIT`, `VoidIT` and discount tests must stay green after `CheckBalance` moves onto `OrderTotals`.
  - `businessDateIsSoldOnNotUtcDate`: a 11:30 p.m. Pacific sale lands on that local date, not the UTC next day; a guest order with no `sold_on` uses its local `opened_at` date.
  - `openGuestOrderIsNotASale`, `fullyVoidedOrderNetsToZero` (an accepted order).
  - `tipsAndCollectedBySucceededPaymentsOnly`: failed and canceled payments are left out; the tip is part of `collected`, not `tendered`; an offline claim's payment is found through `claim_check_id`.
  - `rollupAcrossLocationsSameCurrencyOnly`.
  - `locationOutsideScopeIs403NotFiltered`, `otherMerchantLocationIs404`, `rangeOver92DaysIs400`.
- **Not in B14:** CSV export (B18), PMIX and the void and discount detail lists (B15), labor and tips by person (B16), card and platform fees and payouts (B17), refunds (B13r), a late-night cutoff hour, hourly breakdowns, the admin web screens (B19).

**Defaults for the owner to approve:**
1. Net = gross − voids − discounts − comps; voids are shown in gross and taken off, like the B13 plan said.
2. Business date is the local calendar date of the sale; no late-night cutoff hour in v1.
3. Worked out when asked (no stored report tables), up to 92 days per request.
4. 403 for the whole request if any listed store is outside the person's reach.
5. Stores with different currencies are never added together.

### B14 as built (audit and security review 2026-12-02)

- `payment.OrderTotals` now holds the bill math for whole orders: every check that holds a line (in the database's check-id order, so the odd cent lands where it always did) and the part no check has claimed. `CheckBalance` reads its check's part and adds payments. The report adds up every part, so the two always agree.
- Fixed on the way (found by the RED tests): a service charge was split two ways per check, so two equal checks could both take the odd cent and overcharge by 1 cent. It is now split once across all holders (`splitChecksShareServiceChargeExactly`).
- The report reads one store at a time, in batches of 500 orders, so a 200-store, 92-day request never holds every order at once. A counted order with no totals fails loudly instead of being counted as zero.
- `collectedByMethod` keys come out in a stable order.
- Tests: `SalesReportIT` (13). Full suite: 492 tests, 0 failed.
- Still open: authorization runs about 2 queries per listed store (up to 200 stores); fine for now, fetch grants once if it shows up.

---

## 21. B19 admin web shell (approved by the owner 2026-12-04 with the drafted defaults)

Why: B1–B14 built the whole back office as an API, but an owner has no screen to use it. Toast and Square both give a browser back office, so this is a launch blocker.

**Where:** `web-kds-qr/src/admin/`, the same Preact bundle and build, routed at `/admin`. It is served only from the cloud origin; the LAN hub never serves it. No new npm packages: plain Preact, our `shared/money.ts`, and a small hash-free router on `location.pathname`.

**B19a (this slice): sign-in, the shell, catalog and publish, sales.**
- **Sign-in:** email and password, then the TOTP code (or first-time MFA enrollment with the QR and recovery codes). Sign out. The 429 `Retry-After` is shown as "try again in N seconds".
- **Shell:** a left nav (top bar on phones). It shows only the sections the user's permissions allow, and a store picker lists only stores the user can see.
- **Catalog:** item list with search, then an item editor: name, base price, price levels, per-store overrides, and modifier groups. A save sends `If-Match`. A 412 shows "someone else changed this" with Reload, and never overwrites.
- **Publish:** pick stores, see the preview diff, publish, then see the result per store (published / unchanged / failed). Publish is synchronous today, so there is no polling; the planned `PublishStatus.test.pollsPerLocationStatus` becomes `.showsResultPerLocation`.
- **Sales:** the B14 report with store and date-range pickers, per-store rows and a per-currency rollup. Money is always formatted from integer cents.

**Two small backend changes (RED IT first):**
1. `GET /admin/session` also returns the user's grants: `[{scopeKind, scopeId, permissions}]`. The UI only hides what the user cannot use; the server still checks every call, so hiding is never the security.
2. **CSRF token after a reload.** The token comes back only at login, and the server keeps just its hash, so a page reload loses it. The default is to keep it in `sessionStorage` (per tab, cleared when the tab closes); a new tab or a lost token signs in again. Option B is a `POST /admin/session/csrf` that rotates the token. It would need its own guard and would break other open tabs, so it is not the default.

**Tests (Vitest + jsdom, RED first):**
- `AdminRoutes.test.hidesNavForMissingPermission`, `.storePickerListsOnlyGrantedStores`, `.unknownPathShowsNotFound`
- `Session.test.mfaStepRequiredBeforeShell`, `.csrfHeaderSentOnEveryNonGet`, `.lost401ReturnsToSignIn`, `.rateLimitShowsRetryAfter`
- `CatalogEditor.test.showsConflictOn412`, `.priceInputParsesToCentsNoFloat` (for example `"12.30"` → 1230, and `"1.005"` is rejected)
- `PublishStatus.test.showsResultPerLocation`
- `SalesReport.test.rollupPerCurrencyNeverMixed`
- Backend: `AdminSessionIT.meReturnsGrantsForOwnMerchantOnly`

**Later slices:** B19b staff, jobs and PINs; B19c time clock edits and tip pools; B19d discounts, roles and audit.

**Security:**
- The admin page is served with CSP `default-src 'self'`, `frame-ancestors 'none'` and no inline script.
- The page never sees the cookie (HttpOnly). It calls same-origin `/api` with `credentials: 'same-origin'`.
- The PIN is shown once after `POST /employees/{id}/pin` (B19b) and never stored.
- `/security-review` runs at the end of the slice.

**Open questions (drafted defaults):**
1. Keep the CSRF token in `sessionStorage`, so a new tab means signing in again? **Default: yes.**
2. Is the admin desktop-first but usable on a phone, with no PWA or offline? **Default: yes.**
3. Does B19a include English only, with copy kept in one file for later translation? **Default: yes.**

### B19a as built (2026-12-04)
- `GET /admin/session` adds `grants` (none for a pending session). The admin web lives at `/admin` in the same bundle. Caddy serves `/admin*` with `X-Frame-Options: DENY`, `frame-ancestors 'none'` and `no-store`.
- **Changed from the plan:** the sign-in page does not do first-time MFA setup. The server lets a password-only session reach only the code step, so an account without MFA is told to ask an owner for a setup link (B1c). The setup-link page (`/admin/setup`) moves to B19b.
- The audit found that a 401 from `GET /admin/session` after a reload left the page stuck, and that a timed-out code step could not be retried. Both now return to a fresh sign-in with a "you were signed out" note.
- The item editor edits name and base price and shows store prices. Editing store prices, price levels and modifier groups moves to B19b.
- Checked in a browser on the built bundle: the sign-in page renders styled with no console errors. The signed-in screens still need a run against a live backend.

## 22. B19b admin web: setup link, staff, jobs and PINs, store prices (approved by the owner 2026-12-12 with the drafted defaults)

Why: owners still need the API to add staff, issue POS PINs, and set store prices. Toast and Square do all of this on one web screen. Every endpoint already exists (B1c, B5, B6, B9), so B19b is **frontend only**: no migration and no backend change.

**Screens (same bundle, `web-kds-qr/src/admin/`):**
- **Setup link `/admin/setup#<token>`:** reads the token from the URL fragment, then calls `POST /admin/setup/start`. It shows the email, the TOTP secret as text, and an `otpauth:` link. The user enters a display name, a password and the first code, which calls `/admin/setup/finish`. It shows the recovery codes once, with "I saved these" before it goes to sign-in. 404 shows "this link has expired, ask for a new one". 401 shows "wrong code".
- **Staff:** a list of people with search and an archived toggle. The edit form covers name and owner equity/active management. Saves send `If-Match`, and a 412 shows Reload (the same pattern as the catalog). **Jobs per person:** add a job at a store with a wage in cents, change the wage or overtime-exempt flag, and end an assignment. Wage fields show only when the user has `WAGE_EDIT` at that store.
- **Reset PIN:** asks "Reset PIN for Ana?", then shows the 6-digit PIN once in a dialog with "Done". It is never kept in state after the dialog closes, never logged, and never put in a URL. A 409 shows "try again".
- **Jobs:** list, add and edit (name, tipped, manager/supervisor, BOH, default wage), then archive. Only merchant-wide `STAFF_MANAGE` sees edit.
- **Store prices in the item editor:** set or clear a per-store override, set or clear a price-level price, and attach or detach modifier groups. **Price levels:** list, add, rename, archive, and assign a level to a store.

**Tests (Vitest + jsdom, RED first):**
- `Setup.test.readsTokenFromFragmentNotQuery`, `.recoveryCodesShownOnceThenSignIn`, `.expiredLinkShowsAskForNew`
- `Staff.test.wageHiddenWithoutWageEdit`, `.conflictOn412ShowsReload`, `.wageParsesToCentsNoFloat`
- `Pin.test.pinShownOnceAndClearedOnClose`, `.pinNeverInUrlOrStorage`
- `Jobs.test.editHiddenWithoutMerchantStaffManage`
- `StorePrices.test.overrideSetAndClear`, `.priceLevelPriceInCents`

**Security:** the setup token stays in the fragment, and the page clears it from the address bar with `history.replaceState` right after reading it. The PIN and recovery codes live only in component state and are dropped on close. No new npm packages. `/security-review` runs at the end (auth and PIN).

**Open questions (drafted defaults):**
1. The setup page shows the TOTP secret as text plus an `otpauth:` link (a phone opens it in the authenticator app), with **no QR image**, because a QR needs a new package or a hand-written encoder. **Default: yes; add a QR in a later slice.**
2. Does Reset PIN need a second confirm? **Default: one confirm dialog.**
3. Is the user list and role grants screen (`/admin/users`, `/admin/role-grants`) B19d, not B19b? **Default: yes.**

### B19b as built (audit and security review 2026-12-12)
- New pages:
  - `/admin/setup` (the setup link)
  - Staff (list, editor, jobs per person, PIN)
  - Jobs
  - Price levels (add, rename, archive, give to a store)
  - Store and price-level prices in the item editor
- Shared bits live in `admin/common.tsx`. `saveItem` now uses the same `saveVersioned` as staff and jobs.
- **Audit fixes:**
  - A store-level manager saves only the name. Owner fields are sent only by a merchant-wide manager, and only when changed.
  - When a store-level manager adds a person, they must pick a job and store; the server refuses without them.
  - The wage field reloads the saved wage when editing starts.
  - A price field keeps what was typed if the save fails.
  - A 409 on setup finish says "open the link again" instead of "already set up".
- **Moved to a later slice:**
  - Attaching modifier groups in the item editor, because the item view does not list attached groups.
  - The overtime-exempt flag, because the employee view does not return it.
  - Showing which price level a store uses now, because the location view does not return it.
- Security review: no findings. The setup token is read only from the fragment and cleared at once. The PIN, recovery codes and TOTP secret stay in memory only. All writes go through the CSRF client.
- Checked in a browser on the dev server with stubbed API replies: setup to recovery codes; the PIN shown and then cleared; the wage edit sends If-Match; a store price is sent in cents. A run against a live backend is still to do.

## 23. B19c admin web: time clock edits and tip pools (approved by the owner 2026-12-12 with the drafted defaults, relayed by Session Manager)

Why: B10 and B11 built time edits, punch review, the overtime week and tip pools as an API only. A manager has no screen to fix a missed clock-out or close a day's tips. Toast and Square both do this on the web back office [T7][T9]. The API mostly exists, so B19c is mostly frontend.

**Two small read-only backend additions (RED IT first, no migration):**
1. `GET /admin/time-settings` returns `{timezone, workweekStartDow, timeLockedThrough, myEmployeeId}` for the caller's business. It needs `TIME_EDIT` or `REPORTS_LABOR` at any store. Today no read returns the workweek day or the lock date (the week reply has the zone, and the lock PATCH only echoes what was sent). Without the workweek day the page cannot pick a valid week start (the week preview is 422 on a wrong day). `myEmployeeId` is the caller's linked person (`employee.app_user_id`), or null, so the page can hide Edit on the caller's own entries; the server still refuses self-edits.
2. `GET /admin/stores/{id}/roster` returns the people and jobs at one store: `{people: [{employeeId, displayName, jobs: [{jobId, name}]}], jobs: [{jobId, name, tipped, manager, supervisor, boh}]}`. Open assignments only, names only, never wages. It needs `TIME_EDIT`, `TIPS_MANAGE` or `REPORTS_LABOR` at that store. Today `/admin/employees` and `/admin/jobs` need `STAFF_MANAGE`, so a shift lead with only `TIME_EDIT` could not pick a person for a missed shift, and a tips manager could not pick jobs for the rule.

**Screens (same bundle, `web-kds-qr/src/admin/`):**
- **Time entries** (nav "Time", shown for `TIME_EDIT` or `REPORTS_LABOR`): pick a store and a date range (default this workweek). Entries by day: person, job, in, out, worked hours, breaks, source, and a "needs review" badge with its reason. Filters for "needs review only" and one person. Wages show only when the reply has them (the server hides them without `WAGE_EDIT`). Times and date ranges use the business's time zone, as the API does.
  - With `TIME_EDIT` at the store: **Add missed shift** (person and job from the roster, in, out, reason), **Edit** (job, in, out, reason; sends `If-Match`; 412 shows Reload), **Void** (reason). The reason is required, 1 to 200 characters.
  - No Edit or Void on: the caller's own entries, voided entries, and entries on or before the lock date (shown with a lock).
- **Punch review** (on the Time page, `TIME_EDIT`): offline punches the server flagged, with the reason, and **Mark resolved** (reason).
- **Week** (on the Time page, `REPORTS_LABOR`): pick a week that starts on the business's workweek day. Per person: hours, overtime hours, exempt, and regular rate and total only when the reply has them. A note says "excludes bonuses and service charges".
- **Pay period lock** (merchant-wide `TIME_EDIT` only): shows the lock date and sets or clears it, with a confirm.
- **Tips** (nav "Tips", shown for `TIPS_MANAGE` or `REPORTS_LABOR`). Tip days use the **store's** time zone (`LocationView.timezone`), not the business's.
  - **Rule:** basis (hours or points) and the receiving jobs from the roster. Points only show for POINTS; on HOURS the page sends points 1, because the server needs 1 to 1000 for every job. Only `TIPS_MANAGE` may save. A store with no rule yet (GET is 404) shows "No rule yet".
  - **Preview a day:** tips, members with hours, weight and share, people skipped with the reason, and warnings. A closed day previews its adjustment pool. With no rule, preview is 409, shown as "set a rule first".
  - **Close the day** (`TIPS_MANAGE`): one confirm with the total and the number of people, then it sends the previewed policy id.
  - **History:** closed pools for a date range with shares.
- Money is always from integer cents (`shared/money.ts`). Hours come from seconds, rounded only for display.

**Errors:** these endpoints return a bare status with no code, so each screen shows one plain message per status, naming the likely causes:
- time edits 409: the time is locked, it touches a closed tip day, it overlaps another shift, a break would fall outside the shift, or the entry was voided;
- 428 (no If-Match) is a page bug, shown as "reload and try again";
- 403 on an edit: "you cannot change your own time or someone with more rights";
- week 409: "someone is still clocked in this week"; week 422: a wrong start day or mixed currencies;
- rule 422: "a manager, supervisor, kitchen or untipped job cannot be in this pool, and points must be 1 to 1000";
- close 409: "the day is not over, someone is clocked in or needs review, or the rule changed; preview again".
Server error codes are left for a later backend slice.

**Tests (Vitest + jsdom, RED first):**
- `Time.test.editAndVoidHiddenWithoutTimeEdit`, `.ownEntryHasNoEdit`, `.lockedOrVoidedEntryHasNoEdit`, `.reasonRequiredBeforeSave`, `.editSendsIfMatchAndShowsReloadOn412`, `.wageShownOnlyWhenReturned`, `.rangeUsesBusinessZone`
- `Week.test.weekStartsOnWorkweekDay`, `.payHiddenWhenNotReturned`, `.openEntryShowsStillClockedIn`
- `Punch.test.resolveNeedsReason`
- `Lock.test.onlyMerchantTimeEditSees`
- `Tips.test.ruleSaveHiddenWithoutTipsManage`, `.hoursBasisSendsPointsOne`, `.noRuleShowsNoRuleYet`, `.closeSendsPreviewedPolicyId`, `.sharesSumToTipsInCents`, `.skippedShownWithReason`, `.dayUsesStoreZone`
- `nav.test`: Time and Tips follow their permissions.
- Backend: `TimeSettingsIT.returnsZoneWorkweekLockAndMyEmployee`, `.needsTimeEditOrReportsLabor`, `.otherMerchantNeverSeen`; `StoreRosterIT.openAssignmentsOnlyNoWages`, `.needsTimeTipsOrLaborAtThatStore`, `.otherMerchantStoreIs404`

**Not in B19c:** editing breaks (no admin break API), moving an entry to another store, changing the timezone or workweek day, the overtime-exempt flag, payroll export, the labor report (B16), discounts, roles and audit (B19d).

**Security:** both new endpoints are read-only, scoped to the caller's business, and return no wages. `/security-review` runs at the end.

**Open questions (drafted defaults):**
1. Add the two small read endpoints (time settings, store roster)? **Default: yes.**
2. Time entries use the business's time zone and tip days the store's, as the API does today? **Default: yes.**
3. Closing a tip day needs one confirm showing the total and the number of people? **Default: yes.**
4. One plain message per status now, with server error codes later? **Default: yes.**

### B19c as built (audit and security review 2026-12-12)
- **New pages:**
  - Time: shifts by day, add a missed shift, edit, void, punch review, week and overtime, and the pay period lock.
  - Tips: the pool rule, preview and close a day, and history.
- **New backend reads:** `GET /admin/time-settings` and `GET /admin/stores/{id}/roster`. Neither needs a migration. The roster leaves out archived people, ended jobs and archived jobs.
- **Audit fixes:**
  - An edit sends only the fields that changed, so an untouched time keeps its seconds.
  - Save stays off until something changes. Clearing a clock-out is refused, because the server would ignore it.
  - A time skipped by a spring-forward clock change is refused instead of moved.
  - A slow, older reply never replaces a newer one when the range or filter changes.
  - A saved tip rule drops jobs the page cannot show.
- **Differences from the plan:**
  - The Time page has tabs for Shifts, Punch review, Week and overtime, and Pay period lock. A tab shows only when the user holds its permission at that store.
  - Manager and supervisor jobs cannot be ticked in the tip rule. Kitchen and untipped jobs are labeled, and the server decides, since only it knows whether the store takes a tip credit.
  - Close is off when a day has no tips and no refunds.
- Security review: no findings at 8 or above. Both reads are scoped to the business and the store, and return no wages.
- **Checked in a browser** on the dev server with stubbed API replies:
  - your own shift and a locked shift show no Edit;
  - an edit sends only the changed clock-out, with `If-Match`;
  - the week shows overtime and pay;
  - a tip day previews, skips a manager with the reason, and closes with the previewed policy id.
- **Still open:**
  - A run against a live backend.
  - On a fall-back day, an hour that happens twice takes the first one.
  - The dev server blocks Vite's inline styles under its CSP, so pages there look unstyled. The built bundle is styled.

## 24. B19d admin web: discounts, roles and the audit log (approved by the owner 2026-12-14 with the drafted defaults)

Why: B12 (discounts), B1–B4 (roles and grants) and B3 (audit) exist as an API only. An owner cannot add a happy-hour rule, give a manager a role, or see who changed a price without calling the API. Discounts need no backend change. Roles and the audit log need small backend reads the API does not have yet.

**Backend additions (RED IT first, no migration):**
1. `GET /admin/role-grants` lists grants: `[{id, userId, roleId, role, scopeKind, scopeId}]`. A merchant-wide `STAFF_MANAGE` sees all; anyone else sees only grants at scopes where they hold `STAFF_MANAGE` (the same rule `GET /admin/users` uses). Today nothing returns existing grants, so the page could not show or revoke them.
2. `GET /admin/audit?from=&to=&entityKind=&entityId=&actorUserId=&locationId=&before=<cursor>&limit=` returns events newest first: `{events: [{id, at, action, entityKind, entityId, locationId, actor: {kind, id, name}, approver: {id, name} | null, before, after, requestId}], next}`. Limit 1–200, default 50; the cursor is `(at, id)`.
   - Needs `AUDIT_READ`. A merchant-wide holder sees every event. A group or store holder sees only events whose `location_id` is in their scope; events with no store (business-level) are merchant-wide only.
   - Actor names come from `app_user`, `employee` or `device`, all in the caller's business.
   - `before`/`after` are already redacted of secrets when written, but not of wages. The reply removes `wageCents` and `defaultWageCents` (written by `EMPLOYEE_JOB_ADDED`, `EMPLOYEE_JOB_CHANGED`, `JOB_CREATED`, `JOB_CHANGED`) unless the caller has `WAGE_EDIT` where the event happened (see question 4). `EMPLOYEE_CHANGED` also carries `ownerEquityBps` and `ownerActiveMgmt` (see question 7).
   - Several staff and job events are written with no store, so they are merchant-wide only under the rule above.
   - Reading the audit log is not itself audited (see question 5).
3. `GET /admin/session` gains `owner: boolean` (the caller holds the business-wide Owner role). Today the session lists only scopes and permissions, so the page cannot tell an owner from a group admin, who holds the same permissions. Reset MFA is owner-only and only an owner may give or remove Owner, so the page needs this to show those controls.

**Screens (same bundle, `web-kds-qr/src/admin/`):**
- **Discounts** (nav "Discounts", `MENU_EDIT`): list with search, and add or edit a rule:
  - name; kind (percent, amount, open percent, open amount); value, typed as a percent or dollars and sent as `pctPpm` or `amountCents` (integers, never floats); caps for open kinds;
  - applies to check or items (item picker from the catalog); comp (forces 100% and approval); needs approval;
  - schedule: days plus start and end, in the store's time zone, end before start crosses midnight; empty means any time;
  - owner scope (business, group or store) on create only; kind, applies-to, comp and currency are fixed after create, as the API requires.
  - Edits send `If-Match` and only changed fields; 412 shows Reload. Archive with a confirm.
  - Only callers with `MENU_EDIT` at the rule's owner scope see Edit and Archive. The view has no edit flag, so the page works it out from the session grants and group members (`storesWith`); the list also returns rules the caller may only read.
  - A comp forces percent 100%, applies to items, and needs approval; the page locks those fields when Comp is ticked.
  - Create returns only `{id, version}`, so the page reloads the rule after saving. Archived rules are not listed by the API, so they are not shown.
- **Users and roles** (nav "Users", `STAFF_MANAGE`): the users the caller may see, with a "disabled" badge, each with their grants (role at business, group or store, named from the existing locations and groups reads).
  - **Give a role:** pick a role and a scope. The page offers only roles whose permissions the caller holds at that scope, and Owner only to an owner, matching the server. 409 shows "already has this role".
  - **Remove a role** with a confirm. 409 on the last owner shows "a business needs at least one owner".
  - **Reset MFA** (existing `POST /admin/users/{id}/mfa-reset`, owner only, not on your own account): confirm, then show the new setup link once with Copy, never stored. 409 on your own account shows "use Re-enroll on your own account".
  - A read-only list of roles and their permissions.
- **Audit log** (nav "Audit", `AUDIT_READ`): filters for dates (business time zone), store, kind of thing, and person; newest first with "Load more". Each row shows when, who (and approver), action in plain words, and what changed as a before/after list of fields. Values are shown as text only.

**Errors:** bare statuses, one plain message each, as in B19c: 400 "check the values"; 422 "an item or the currency does not fit this store"; 409 archived, already granted or last owner; 412 Reload; 428 "reload and try again"; 403 "you do not have rights for that".

**Tests (Vitest + jsdom, RED first):**
- `Discounts.test.percentSentAsPpmAmountAsCents`, `.editSendsOnlyChangedWithIfMatch`, `.fixedFieldsLockedAfterCreate`, `.compForcesFullItemAndApproval`, `.scheduleCrossesMidnight`, `.editHiddenWithoutMenuEditAtOwner`
- `Users.test.offersOnlyRolesCallerHolds`, `.ownerOnlyOfferedToOwner`, `.mfaResetOnlyForOwnerNotSelf`, `.lastOwnerShowsMessage`, `.mfaResetLinkShownOnceNotStored`
- `Audit.test.loadMoreUsesCursor`, `.changedFieldsListed`, `.valuesRenderedAsText`
- `nav.test`: Discounts, Users and Audit follow their permissions.
- Backend: `RoleGrantsListIT.merchantManagerSeesAll`, `.storeManagerSeesOnlyTheirScopes`, `.otherMerchantNeverSeen`; `AuditReadIT.needsAuditRead`, `.storeReaderSeesOnlyTheirStores`, `.businessEventsMerchantWideOnly`, `.cursorPagesNewestFirst`, `.wageCentsAndDefaultWageCentsHiddenWithoutWageEdit`, `.otherMerchantNeverSeen`; `AdminSessionIT.ownerFlagOnlyForBusinessOwner`

**Not in B19d:** inviting a new back-office login, disabling a login, and custom roles (no API for any of them; see questions 1–3); CSV export of the audit log.

**Security:** the new endpoints are read-only and scoped to the caller's business. The MFA reset link is shown once and kept only in memory. `/security-review` runs at the end (roles and MFA reset).

**Open questions (drafted defaults):**
1. There is no API to invite a new back-office login (only the owner CLI and MFA reset make setup links). Add one in B19d, or a later slice? **Default: later slice.**
2. There is no API to disable a login. Add it in B19d, or later? **Default: later.**
3. Custom roles (a business making its own role) have tables but no API. **Default: later; B19d lists and grants the built-in roles only.**
4. Hide wage values in audit before/after from readers without `WAGE_EDIT`? **Default: yes.**
5. Should reading the audit log write its own audit event? **Default: no.**
6. A store-level `AUDIT_READ` sees only events at its stores, not business-level ones? **Default: yes.**
7. Hide owner equity and active-management values in audit from readers without business-wide `STAFF_MANAGE` (the Staff page already shows them only to those)? **Default: yes.**

### B19d as built (audit and security review 2026-12-14)
- **New pages:** Discounts (list, add, edit, archive), Users and roles (grants per person, give and remove a role, reset sign-in codes for owners), and the Audit log (filters, Load more, before/after as text).
- **New backend:** `GET /admin/role-grants`, `GET /admin/audit`, and `owner` on `GET /admin/session`. No migration.
- **Test fixes after RED** (no assertion weakened):
  - `AuditReadIT.cursorPagesNewestFirst`: the paging reads filter to discount events, and the test's events sit after the setup's login events, so only the test's own rows are counted.
  - `nav.test`: two exact section lists grew to include the new Discounts and Users sections.
- **Audit fixes:**
  - A discount value typed differently but equal ("20.0", "5") is no change.
  - The discount editor drops a reply for a rule it no longer shows.
  - Load more drops a reply that belongs to an older search.
- **Limits found while building:**
  - A discount's schedule cannot be removed once set (the API keeps the old one when none is sent). The page says to archive and add a new discount.
  - Archived discounts are not listed by the API, so they are not shown.
  - The Audit page shows times in the business's zone when the reader may read time settings; otherwise it uses the first store's zone.
- Security review: no findings. The audit query binds every value. Every read is filtered by the caller's business. The MFA setup link stays in page memory only.
- Checked in a browser on the dev server with stubbed API replies: a discount edit sends only `{pctPpm}` with If-Match; your own account has no reset; the reset link shows once and is not stored; the audit log pages by cursor and shows HTML in the data as plain text. A run against a live backend is still to do.
