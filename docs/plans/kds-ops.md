# KDS and kitchen operations — parity plan (pending approval)

Goal: a browser KDS that a high-volume, full-service, multi-location kitchen picks over Toast KDS or Square KDS.
Scope: `/web-kds-qr/src/kds`, `backend/.../kds`, `backend/.../order/KdsTickets`, `backend/.../realtime`, kitchen
parts of `/android-pos/.../hub`. Online-ordering screens belong to the guest-online session; reports screens belong
to the back-office session. This plan only defines the kitchen data they read.

Status: plan only. No production code until approved. Each slice is strict TDD (RED tests committed first).

---

## 1. What exists today (2026-11-27)

| Area | Today | Where |
|---|---|---|
| Ticket | One ticket per fired **course**: table, course no, state, lines (name, qty, station, modifier names). No times, no flags, no notes, no seat. | `order/KdsTickets.java`, `kds/board.ts` |
| Board | Snapshot `GET /kds/board` (max 200) + SSE `/kds/stream` with one-time ticket and `lastEventId` replay. Gap-free, ordered (per-location lock + event log). | `kds/KdsController.java`, `realtime/*` |
| Actions | Course-level only: FIRED→BUMP→READY→SERVE, RECALL back. Optimistic `expectedFrom`, 409 → refetch. | `shared/course.ts`, `KdsController.transition` |
| Stations | `kds_station(id, location_id, name)`, `menu_item.kds_station_id` (one station per item). Station picker filters lines **client-side**. No expo role, no per-station bump. | `V1__baseline.sql:130,158`, `board.ts ticketsFor` |
| 86ing | Atomic decrement at commit (`OrderCommitService`), manual 86 (`EightySixService`), `availability` topic. | `menu/*`, `order/OrderCommitService.java` |
| Courses / fire | Course state machine shared by backend, Android and web (`shared-test-vectors`). Fire/hold from POS only. | `shared/course.ts` |
| LAN hub | Android `HubForegroundService` + Ktor `HubServer`: mDNS, QR pairing URL, SSE `course` events. **Hub events carry only `courseId` + state; lines are empty** — offline KDS shows blank tickets. | `pos/hub/*`, `KdsApp.tsx` hub branch |
| Alerts | New-ticket bell (Web Audio, unlocked by "Start shift"). Guest-order "awaiting" notice. | `kds/bell.ts` |
| Layout | Auto-fill grid, 260 px cards, mouse/touch buttons. No bump-bar keys, no density modes. | `styles.css:89` |
| Missing | Timers, color alerts, all-day, expo, item bump, rush/VIP, allergens, notes, printers, prep-time firing, throttling, speed reports. | — |

## 2. What Toast and Square do (public docs)

- **Stations and expo.** Toast: each device is *expediter* or *prep station*; a prep station's "Send to" is station, expo
  or both; if nothing sends to expo, everything does. Square: stations route by category; expo sees items prep finished,
  can recall to expo, prep or both; "complete on expo" can clear one device or every station.
- **Timers.** Square: yellow and red thresholds in minutes, per location; new-ticket sound toggle. Toast shows ticket
  time (sent) separately from fire time.
- **All day.** Toast: grouped by item, or by item + modifier; optional "include held items". Square: one count per item,
  optional split into fired vs held.
- **Courses.** Square: fire held courses from expo (setting), whole courses only, not offline. Toast: automated and
  expediter course firing.
- **Fire by prep time.** Toast: per-item prep seconds; items wait greyed/italic on expo and auto-fire so a course
  finishes together; expo may override. KDS only, not printers. Square: staggered prep times are per-device, not synced.
- **Modifiers / allergens.** Square: per-modifier KDS colour; "modifier highlighting" that dims the item name and hides
  unrouted modifiers. No first-class allergen flag on Square (community request open).
- **Printers.** Square printer profiles filter by category and source device; KDS tickets are not auto-printed.
- **Throttling.** Toast quote-time strategies: Manual, SmartQuote, Kitchen Capacity (orders or items per 15 min, applies
  to all channels), Order Price; throttle delay adds to prep time.
- **Offline.** Toast KDS keeps working on the LAN through a hardwired local hub; same subnet only; no online orders;
  reports fill in after resync. Square cannot fire courses offline.
- **Speed of service.** Neither publishes a clear per-station KDS timing report; Square has drive-thru speed reports.
  This is a place to lead.

Sources: [Toast KDS overview](https://doc.toasttab.com/doc/platformguide/platformKDSOverview.html),
[Toast fire by prep time](https://doc.toasttab.com/doc/platformguide/adminFireByPrepTime.html),
[Toast ticket vs fire times](https://doc.toasttab.com/doc/platformguide/adminInterpretingTicketTimes.html),
[Toast all-day totals](https://doc.toasttab.com/doc/platformguide/adminReportingTotalsKDS.html),
[Toast course firing](https://support.toasttab.com/en/article/Automated-and-Expediter-Course-Firing),
[Toast quote time strategies](https://doc.toasttab.com/doc/platformguide/adminQuoteTimeStrategies.html),
[Toast throttling](https://support.toasttab.com/en/article/Managing-Online-Order-Volume-Throttling-Orders-1492627940253),
[Toast offline KDS](https://doc.toasttab.com/doc/platformguide/platformOfflineKDSDevices.html),
[Toast offline local sync](https://doc.toasttab.com/doc/platformguide/platformOfflineModeLocalSync.html),
[Square KDS setup](https://squareup.com/help/us/en/article/7944-get-started-with-square-kds-android),
[Square coursing](https://squareup.com/help/us/en/article/7748-coursing-with-square-kds),
[Square printer profiles](https://squareup.com/help/us/en/article/8245-set-up-printer-profiles),
[Square allergen request](https://community.squareup.com/t5/Feature-Requests/Is-there-a-way-to-emphasize-or-highlight-a-food-al/idi-p/674026).
Some Square community threads are years old; re-check before claiming parity in marketing.

## 3. Where we beat them (design stance)

1. **Allergens are first-class**, not a coloured modifier: structured, red, pinned to the top of the line, never hidden by
   modifier filtering, and printed on fallback tickets.
2. **Offline is complete**: the Android hub carries full tickets, item bumps, timers and all-day, so a cloud outage on
   Friday at 8 pm changes nothing in the kitchen. Courses can be fired offline (Square cannot).
3. **Per-station speed of service** from append-only events, free, on every plan.
4. **Zero install, any screen**: any browser, any TV, keyboard bump bars, no proprietary hardware.

## 4. Gap list, ranked by impact

Impact = how often a busy kitchen hits it × how bad it is when missing.

| # | Gap | Why it matters | Slice |
|---|---|---|---|
| 1 | **Offline hub tickets are empty** (no lines, table, modifiers) | Any internet blip at peak blinds the line. Toast's whole offline pitch. | K2 |
| 2 | **No expo screen, no per-station item bump** | Multi-station kitchens cannot run: grill can't bump its steak without bumping the salad. Core Toast/Square feature. | K3 |
| 3 | **No timers or colour alerts** | Cooks can't see late tickets; managers can't push the line. Table stakes. | K1 |
| 4 | **No allergen, note, rush/VIP or modifier highlighting** | Safety risk and missed specials; Square's newest feature area. | K4 |
| 5 | **No all-day counts** (fired + held) | Line cooks batch by all-day; every competitor has it. | K5 |
| 6 | No kitchen printer fallback | Screens die; health-dept and old-school expos want paper. | K7 |
| 7 | No keyboard bump bar / large-screen density modes | Grease, gloves, 32" screens; mouse buttons don't work on a line. | K6 |
| 8 | No fire by prep time / expo fire | Courses finish unevenly; Toast sells this hard. | K8 |
| 9 | No kitchen load → online quote time / throttling | Online orders flood a slammed kitchen. Feeds guest-online session. | K9 |
| 10 | No speed-of-service metrics | Operators manage what they measure; feeds back-office session. | K10 |

## 5. Data model changes (Flyway V12+ — one migration per slice; V8–V11 belong to the admin-auth slices)

All money untouched. All times `timestamptz`; durations `int` seconds. Append-only where it records history.

```sql
-- K1: when the kitchen got it. Derived once from course_transition, stored for fast boards.
alter table course add column fired_at timestamptz;          -- first FIRE, kept across UNFIRE→FIRE
create table kds_alert_policy (                               -- per location, overridable per station
    location_id   uuid not null references location (id),
    station_id    uuid references kds_station (id),
    warn_after_s  int not null default 480  check (warn_after_s > 0),
    late_after_s  int not null default 900  check (late_after_s > warn_after_s),
    unique nulls not distinct (location_id, station_id)
);

-- K3: stations get a role and routing; one item can go to many stations.
alter table kds_station add column kind text not null default 'PREP' check (kind in ('PREP', 'EXPO'));
alter table kds_station add column send_to text not null default 'BOTH' check (send_to in ('STATION', 'EXPO', 'BOTH'));
alter table kds_station add column sort_no int not null default 0;
create table menu_item_station (                              -- replaces the single menu_item.kds_station_id
    menu_item_id uuid not null references menu_item (id),
    station_id   uuid not null references kds_station (id),
    primary key (menu_item_id, station_id)
);
-- backfill from menu_item.kds_station_id; keep the column read-only one release, then drop.
alter table device add column kds_station_id uuid references kds_station (id);  -- what this screen shows

-- One work item per (line, station). State is current; history is in kitchen_task_event.
create table kitchen_task (
    id             uuid primary key,
    order_line_id  uuid not null references order_line (id),
    station_id     uuid not null references kds_station (id),
    state          text not null default 'WAITING' check (state in ('WAITING', 'COOKING', 'DONE')),
    version        bigint not null default 0,
    unique (order_line_id, station_id)
);
create table kitchen_task_event (                             -- append-only (trigger like course_transition)
    seq        bigserial primary key,
    task_id    uuid not null references kitchen_task (id),
    from_state text not null, to_state text not null,
    device_id  uuid, actor_id uuid,
    at         timestamptz not null default now()
);

-- K4: flags, notes, allergens.
alter table orders add column priority text not null default 'NORMAL' check (priority in ('NORMAL', 'RUSH', 'VIP'));
alter table order_line add column kitchen_note text check (length(kitchen_note) <= 140);
create table allergen (code text primary key, label text not null);   -- seeded: FDA big 9 + common extras
create table order_line_allergen (
    order_line_id uuid not null references order_line (id),
    allergen_code text not null references allergen (code),
    primary key (order_line_id, allergen_code)
);
alter table modifier_option add column kds_highlight text check (kds_highlight in ('NONE', 'BOLD', 'RED', 'BLUE'));

-- K7: printers.
create table kitchen_printer (
    id uuid primary key, location_id uuid not null references location (id),
    station_id uuid references kds_station (id), host inet not null, port int not null default 9100,
    mode text not null default 'FALLBACK' check (mode in ('ALWAYS', 'FALLBACK', 'OFF'))
);

-- K8: prep time.
alter table menu_item add column prep_s int check (prep_s between 0 and 7200);
alter table kitchen_task add column fire_at timestamptz;      -- null = now; WAITING until fire_at

-- K9: capacity.
create table kitchen_capacity (
    location_id uuid primary key references location (id),
    items_per_15m int check (items_per_15m > 0), orders_per_15m int check (orders_per_15m > 0)
);
```

Board indexes: `kitchen_task (station_id) where state <> 'DONE'`, `course (fired_at) where state in ('FIRE','PREPPING','READY')`.

## 6. Event changes

| Topic | Payload (cloud and hub identical) | When |
|---|---|---|
| `course` (v2) | Ticket + `firedAt`, `priority`, `seat`, per-line `tasks[{station, state}]`, `allergens[]`, `note`, modifier `highlight` | Course transition (as today) |
| `task` (new) | `{taskId, courseId, lineId, station, state, version, at}` — small, for item bumps | Station bumps or recalls an item |
| `kitchen` (new) | `{station, open, late, avgCookS}` per station, debounced 5 s | Feeds expo header and K9 |
| `availability` | unchanged | 86 / decrement |

Rules:
- Ticket payloads stay in `KdsTickets` so the snapshot and the stream build the same shape (one builder, one test).
- Times come from the server (or hub) clock; the browser shows `now - firedAt` using a skew offset taken from the
  `Date` header of the snapshot. No client clock in the data.
- New fields are additive; old clients ignore them. `shared-test-vectors` gains `kitchen_task` transitions so
  backend, hub (Kotlin) and web agree: `WAITING→COOKING (fire)`, `COOKING→DONE (bump)`, `DONE→COOKING (recall)`.
- Course becomes READY automatically when every task with `send_to` ≠ STATION-only is DONE, or by expo bump
  (expo bump marks all tasks DONE). Course RECALL from expo returns chosen stations' tasks to COOKING.
- Hub: `HubServer` gets the same `course` v2 and `task` payloads built from Room (needs the Room join that
  §11.4 of the architecture plan left open). The KDS client then has one code path for both modes.

## 7. Thin TDD slices

Each slice: RED tests committed, then minimal code, `./gradlew :backend:check` (one Gradle run at a time),
`npm test` in `web-kds-qr`, sonnet audit vs `CLAUDE.md`, stop and `/compact`.

**K1 — Timers and colour alerts.** RED: `KdsTicketsTest` ticket has `firedAt` = first FIRE, unchanged by UNFIRE→FIRE;
`board.test.ts` `ageBand(ticket, now, policy)` → `ok|warn|late`; skew test; policy endpoint returns location default
and station override. Code: `course.fired_at`, policy table + `GET /kds/settings`, card colour + mm:ss timer, oldest
first, late tickets pulse once and re-ring the bell.

**K2 — Full tickets on the LAN hub.** RED: Kotlin `HubServerTest` — SSE `course` event after a POS fire carries table,
lines, modifiers, firedAt; hub snapshot equals cloud `KdsTickets` shape for the same order (shared vector JSON);
web `stream.test.ts` hub branch no longer blanks lines. Code: Room join in `CourseBoard`, shared serializer.

**K3 — Stations, expo and item bump.** RED: commit creates one `kitchen_task` per (line, routed station); routing
from `menu_item_station`; `send_to=EXPO` lines skip prep screens; task transitions vs shared vectors; expo bump
completes the course; station recall; 409 on stale version; device bound to a station sees only its tasks
(server-side filter, not client). Web: expo view shows per-line station chips (done/pending) and "3/4 stations".
Code: migration + backfill, `POST /kitchen-tasks/{id}/transitions`, `task` topic, station binding at enroll.

**K4 — Allergens, notes, rush/VIP, modifier highlight.** RED: allergens on a line are always in the payload and never
removed by station filtering; RUSH/VIP sort before NORMAL within the same age band; note ≤140 chars validated at
commit; highlight passes through. Web: allergen row first, red, icon + text (not colour alone, WCAG). POS input of these
fields is the POS-UI session's job — hand-over note left in the shared folder.

**K5 — All-day counts.** RED (pure TS): `allDay(board, station, {groupBy: 'item'|'itemModifiers', includeHeld})` →
counts with fired/held split; updates on every `task`/`course` event without a refetch. Held courses need HOLD tickets in
the snapshot when `includeHeld` (server flag). Web: side rail or toggle view.

**K6 — Bump bar and large-screen layouts.** RED: `keys.test.ts` keymap (1–9 select, Enter bump, R recall, ←/→ page,
standard USB bump bars send these keys); focus never lost after an event. Layouts: `grid` (auto-fill), `rail`
(horizontal, fixed-height columns, split long tickets "cont."), density S/M/L; 1080p and 4K checked; 64 px min touch
targets; high-contrast theme. Settings stored per device on the server (not localStorage) so a swapped tablet keeps them.

**K7 — Kitchen printer fallback.** RED: ESC/POS renderer (pure Kotlin) for a ticket incl. allergens, note, rush;
`ALWAYS` prints on fire; `FALLBACK` prints when the station's KDS has missed 2 heartbeats (≥ 10 s) and reprints nothing
already bumped; dedupe by (task id, version). Printing runs on the Android hub (raw TCP 9100 on the LAN), so it works
offline. No cloud-to-printer path.

**K8 — Fire by prep time and expo fire.** RED: in a course, `fire_at = courseFire + (maxPrep - itemPrep)`; tasks stay
WAITING (greyed on expo, hidden on prep) until `fire_at`; scheduler fires within 1 s; expo override fires now;
single-item courses fire immediately. Expo may fire held courses when the location allows it (offline too, via hub).

**K9 — Kitchen load → online quote time.** RED: `KitchenLoad` from open tasks and capacity → `quoteMinutes` and
`acceptNow|delayUntil` per 15-min bucket; same for all channels. Expose `GET /kitchen/load` (internal) and the
`kitchen` topic. Guest-online session owns the guest-facing quote and pause; hand-over note in shared folder.

**K10 — Speed-of-service data.** RED: from `course_transition` + `kitchen_task_event`: per ticket fire→ready,
ready→served, per station cook time, late %, by daypart and channel; offline events from the hub merge in by event
time without double counting (idempotent by hub seq). Back-office session builds the report screens on top.

Order: K1 → K2 → K3 → K4 → K5 → K6 → K7 → K8 → K9 → K10. K1 and K2 are independent and small; K3 is the big one.

## 8. Performance targets

| Measure | Target | How tested |
|---|---|---|
| POS fire → KDS paint, LAN hub | p95 < 100 ms, p99 < 250 ms | Hub load test (K2), timestamps in event vs `performance.now()` |
| POS fire → KDS paint, cloud | p95 < 300 ms same region | `SseRealtimeIT` timing assertion (loose) + staging probe |
| Item bump → expo update | p95 < 100 ms LAN | K3 IT |
| 86 / decrement → all screens | < 100 ms (CLAUDE.md) | existing availability IT |
| Board snapshot, 200 open tickets | server < 50 ms, payload < 300 KB | `KdsTicketsTest` with seeded 200 courses; one query per board, no N+1 (today `withLines` is per-ticket — fix in K1) |
| Render 80 visible tickets | < 16 ms per event (no full re-render) | Vitest + jsdom timing guard; keyed lists |
| Peak volume per location | 600 tickets/hour, 12 KDS + 10 POS on one hub | K2 soak test, 2 h, no memory growth > 10 % |
| Reconnect and replay | < 1 s to live after Wi-Fi drop | `stream.test.ts` + hub IT |
| Printer fallback | prints < 5 s after 2 missed heartbeats | K7 test with fake clock |
| Prep-time auto-fire | within 1 s of `fire_at` | K8 fake-clock test |
| Low-end screen | 60 fps scroll on a 2019 Android TV browser / Fire TV | manual check, recorded |

## 9. Risks and open questions

1. Moving from `menu_item.kds_station_id` to `menu_item_station` touches menu admin (back-office session). Proposal:
   backfill and keep both for one release.
2. Hub needs Room data for tickets; the POS-UI session owns Room schema. Coordinate before K2.
3. Allergen capture on the POS and online menu (POS-UI, guest-online). This plan only carries and shows them.
4. Hub clock vs cloud clock for offline timers and speed data: hub is the source of truth while offline; events carry
   hub time and hub seq; cloud keeps both on resync.
5. ESC/POS printer models vary; start with Epson TM-T88/TM-U220 (impact for hot lines) command set.
6. Bump bars: support USB HID keyboard-mode bars only; no vendor drivers (no hardware lock-in).

## 10. Results

### 10.1 K1 — ticket timers (done 2026-11-27)

Commits bb2df24 (RED), 40b366e, 24ad982, 0c15d1a (RED), 86d2dfa. `course.fired_at` (V12, backfilled from
`course_transition`), `kds_alert_policy` (one location default, per-station overrides, `late > warn`),
`GET /kds/settings`, `serverTime` on the board. Web: `timers.ts` (skew, age bands, m:ss, late bell that stays quiet
when the timers themselves change). 197 backend ITs and 78 web tests pass. Changes from the plan: `serverTime` is
a board field, not the `Date` header (easier to test). The board N+1 (`withLines` per ticket) is not fixed yet;
it moves to K3, which rewrites that query anyway.

### 10.2 K2 — what exploring found, and the revised slice (pending approval)

The plan assumed the hub only lacked ticket lines. It is worse:
- **Nothing fills the hub board.** `CourseBoard.register` is never called outside tests. POS fires go to Room and
  the outbox only, so an offline KDS shows no tickets at all.
- **Room lacks kitchen data.** `order_line` has name and qty, but no modifier names (option IDs live only in the
  outbox JSON) and no station (`menu_item` in Room has none).

Revised K2, split so each part is small:

**K2a — the hub carries full tickets (hub + web; no Room schema change).**
- `CourseBoard` holds a `HubTicket` (courseId, orderId, table, courseNo, state, firedAt, lines[lineId, name, qty,
  station=null, modifiers]) instead of a bare state. `firedAt` = hub clock at first FIRE, kept on UNFIRE→FIRE.
- The SSE `course` event and the transition reply carry `{hubSeq, ...ticket}`: the same JSON shape as the cloud
  `Ticket`, so the web KDS has one code path (the hub branch stops blanking lines).
- A small `KitchenFeed` interface that `OrderRepository` calls after its Room transaction commits: `placed(ticket
  per course)` and `moved(courseId, state)`. The hub runtime implements it. Modifier names come from Room's
  `modifier_option` table by the option IDs the POS already has at `placeOrder` time.
- RED tests: `HubServerTest` — a registered ticket streams with lines, modifiers, table and firedAt; firedAt survives
  UNFIRE→FIRE; snapshot equals live shape. `OrderRepository` test — placing an order feeds one ticket per course,
  a fire feeds a move, a rolled-back transaction feeds nothing. Web `stream`/`board` test — a hub event becomes a full
  ticket.
- Known limit: the hub board is in memory, so a hub restart mid-outage empties it until K2b.

**K2b — rebuild the board from Room (needs the POS-UI session).** Room migration: `order_line_option(lineId, name)`
and `menu_item.station`, filled by `placeOrder` and `MenuSync`. On hub start, load FIRED/READY courses from Room.
Room's schema is the POS-UI session's area, so this waits for a hand-over with them.

### 10.3 K3 — stations, expo and station bump (detailed draft, pending approval)

Drafted while K2a waits. Cloud only; the hub follows in K2b once it has stations.

**Decisions**
1. **Tasks are made at commit.** `OrderCommitService.commit` is the one path for POS and guest orders, so it inserts
   one `kitchen_task` per (line, routed station), state `WAITING`, in the same transaction as the inventory decrement.
   A line with no routed station gets no task and shows on expo only.
2. **Course fire drives tasks.** FIRE: the course's `WAITING` tasks become `COOKING`. UNFIRE: `COOKING` back to
   `WAITING` (K8 adds `fire_at`). Each change appends to `kitchen_task_event`.
3. **Cooks bump a station's part of a ticket, not single items.** `POST /courses/{id}/stations/{stationId}/bump` and
   `.../recall`, with `expectedVersion` (the course version). This matches how a grill cook works; item-level bump
   can follow if operators ask for it.
4. **The course follows its tasks.** When the last task of a course is DONE, the course goes FIRED→READY in the same
   transaction (system actor, one `course_transition` row). A station recall on a READY course sends it back to
   FIRED. An expo bump marks every task DONE, then READY as today.
5. **Locking:** every task change first takes `select ... for update` on the course row, so two stations bumping at once
   cannot both miss "last task done". The stale check is the course `version`, as today.
6. **Station binding is a default, not a wall.** `device.kds_station_id` sets the screen's starting filter. Stations in
   one location are not a security boundary, so filtering stays client-side (location scoping stays server-side).
7. **One ticket shape.** `Line` gains `tasks[{station, stationId, state}]`; `Ticket` gains `stationsDone`/`stationsTotal`.
   `course` events carry it. There is no separate `task` topic in K3: every task change re-publishes the whole ticket,
   which is small, and the client already handles it.
8. **Fix the board N+1 here.** `board()` loads heads, lines, modifiers and tasks in four queries total, not 2 per ticket.
9. **Routing table:** `menu_item_station` (many stations per item), backfilled from `menu_item.kds_station_id`; the old
   column stays read-only for one release (back-office session told in the hand-over note).

**RED tests first**
- `KitchenTaskIT`: commit makes one task per (line, station), none for unrouted lines; a rolled-back commit (86'd item)
  makes none; fire moves tasks to COOKING; two stations bump → course READY exactly once, even when the bumps race
  (two threads, latch); station recall on READY → FIRED; stale `expectedVersion` → 409; another location's course → 404;
  no device token → 401; every change appends a `kitchen_task_event`.
- `KdsTicketsIT`: a 200-course board runs a fixed small number of queries (count via a `DataSource` proxy), and the
  ticket has tasks and `stationsDone/Total`.
- `shared-test-vectors/kitchen-task-transitions.json` + Java and TS tests over it (Kotlin joins in K2b).
- Web `board.test.ts`: the station view shows only lines with a task for that station; expo shows every line with
  station chips; a bump button acts on the screen's station.

**Performance check:** two-station bump to expo update p95 < 100 ms on LAN (measured in K2b on the hub), and the
board snapshot for 200 tickets at < 50 ms on the server.

K3 audit fixes (2026-11-28): tasks go only to stations at the order's own location, and a station bump or recall on a
held or served course is refused (409 `NOTHING_TO_MOVE`).

### 10.4 K4 — allergens, notes, rush/VIP, modifier highlight (cloud; started 2026-11-28 on the user's go-ahead)

**Decisions**
1. **The POS sends them; the server checks them.** `ORDER_PLACED` gains optional `priority` (`NORMAL`, `RUSH`, `VIP`;
   absent = `NORMAL`; anything else → `INVALID_MUTATION`) and per line optional `note` (trimmed; blank = none; over 140
   characters → `INVALID_LINE`) and `allergens` (codes from the seeded `allergen` table; unknown → `INVALID_LINE`;
   repeats collapse). Older POS builds send none of these and keep working.
2. **Allergens are seeded, not free text:** the FDA nine (`MILK`, `EGG`, `FISH`, `SHELLFISH`, `TREE_NUT`, `PEANUT`,
   `WHEAT`, `SOY`, `SESAME`) plus `GLUTEN`. A free-text allergy goes in the note.
3. **Ticket shape (additive):** `Ticket.priority`, `Ticket.allergens` (every allergen on the course, so a station
   screen still sees the table's allergy when the line is another station's); `Line.note`, `Line.allergens[{code,
   label}]`, `Line.options[{name, highlight}]` next to the old `modifiers` strings. `highlight` is `NONE`, `BOLD`,
   `RED` or `BLUE`, set per modifier option (`modifier_option.kds_highlight`, default `NONE`).
4. **Sorting stays in the browser:** within the same age band (late, warn, ok), VIP and RUSH come before NORMAL;
   otherwise the first-fired order is kept. Late tickets still come first.
5. **Web:** an allergen row first on the line and in the ticket header, red, with a ⚠ icon and the word, never colour
   alone; note in italics; RUSH/VIP badge in the header; highlighted modifiers bold or coloured with a text marker.
6. POS input screens are the POS-UI session's job (hand-over note already in the shared folder). The hub carries these
   fields in K2b.

**RED tests first**
- `KitchenFlagsIT`: priority, note, allergens and option highlight reach the board ticket; ticket-level allergens list
  every line's; absent fields mean `NORMAL`, no note, no allergens; a 141-character note, an unknown allergen and a bad
  priority are each refused and leave no order.
- Web `board.test.ts`: station filtering never drops `Ticket.allergens`; `sortForBoard` puts RUSH/VIP first within a
  band and keeps late first.

**Audit notes (2026-11-28).** Open: `KdsTickets.withLines` now runs 7 queries per ticket (about 1,400 for a 200-ticket
board) against the §8 target; batch by `course_id = any(?)` in its own slice with a query-count test, before K5.
The allergens-kept web test is a regression pin (it passed before the change). Highlights now carry a marker per
colour, not colour alone.

### 10.5 Board query fix (started 2026-11-28 on the user's go-ahead)

Today `board()` runs one head query and then 4 more per ticket (options, allergens, tasks, lines): 801 queries for a
200-ticket board. **Fix:** keep the head query, then run each of the 4 detail queries once for all the board's courses
(`l.course_id = any(?)` with a `uuid[]`), group the rows by course in Java and build the same tickets. `ticket(id)`
uses the same path with a list of one. Output shape and order do not change. No migration.

**RED tests first** — `BoardQueryCountIT` (counts statements through a wrapping `DataSource`): the board for 1 ticket
and for 20 tickets runs the same number of queries, at most 5; batched lines, options, allergens and tasks stay on their
own ticket. Existing `KdsIT`, `KitchenTaskIT` and `KitchenFlagsIT` pin the shape.

### 10.6 K5 — all-day counts (started 2026-11-28 on the user's go-ahead)

Split in two so each half is thin. **K5a (this slice, web only, no server change):** `allDay(board, station, groupBy)`
in `allday.ts`, a pure function of the board, so every stream event updates it with no refetch.
1. Counts `qty` of lines on **fired** courses; ready courses are cooked and left out.
2. A station screen counts only its lines (same rule as `ticketsFor`) and leaves out a line once its task at that
   station is `DONE`. Expo counts every line except one whose station tasks are all `DONE`; a line with no tasks counts.
3. `groupBy: 'item'` keys by name; `'itemModifiers'` by name plus the sorted modifier names.
4. Sorted most first, then by name, then plain before modified.
5. Web: an "All day" toggle in the header shows a panel above the tickets (wrapping rows, so it fits a tablet and a
   wall screen; a true side rail waits for K6 layouts) with the counts for the current station; the choice of
   grouping is a second toggle. Text sizes match the ticket lines; no colour-only meaning.

**K5b (next slice, needs the server):** held courses. `GET /kds/board` gains `held` tickets (HOLD courses) as a
separate list so they never render as tickets; the web board keeps them in their own map from `course` events, and
all-day shows "fired / held" per row. RED: a `KdsIT` case for the held list, and web tests for the split.

**K5b detail (started 2026-11-28 on the user's go-ahead).**
1. `KdsTickets.held(location)`: HOLD courses of committed or closed orders (not a guest order still waiting for
   staff, not a voided one), by order commit time then course number, same 200 cap; built through the batched
   `withLines`. `BoardView` gains `held`.
2. **A new order reaches the screens.** Today a POS order makes no `course` event until it fires, so a screen would
   only learn of held work on its next board fetch. `OrderCommitService.commit` now publishes one `course` event per
   course after its existing events, so the guest-accept `order` event still comes first.
3. Web: `Board.held` is a second map; `applyEvent` puts a HOLD ticket there and takes it off the tickets, and the
   reverse on fire; anything else leaves both. `AllDayRow.held` counts held lines with the same station rule. Sort:
   fired count, then held count, then name. The panel shows "2 Burger, 3 held" (a held-only row: "Burger, 3 held").

**K5b audit notes (2026-11-28).** Fixed: a closed check's leftover hold counted as coming work (held is now open,
accepted orders only); the location test had no order at the other location (now both sides have one; a regression pin, it passed
before); commit built
each course's ticket separately (now one batch for the order); a held-only row read "0 Burger" and the "·"
separator was read aloud (now plain text). Checked: commit-time events go out after the existing `order` and
availability events and only after the transaction commits, so existing stream tests keep their first event.
4. Known gap (not new): a voided order sends no `course` event, so its courses stay on open screens until the next
   board fetch. Checked 2026-11-28: nothing in the backend sets an order to VOID yet (no endpoint, no sync
   mutation), so there is nothing to fix today. Whoever builds order void must publish a `course` event per course
   of the order in the same transaction (`KdsTickets.forOrder`, as commit does) and add a stream test.

### 10.7 K6 — bump bar and large-screen layouts (detailed draft, pending approval)

What exists: tickets are buttons only (`Bump`, `Recall`, `Served`, station bump); no keyboard handling, one grid
layout, no density setting. Settings come from the location (`KdsSettings`, K1 timers), nothing per device.

Split in two so each half is small:

**K6a — keyboard / bump bar (web only, no migration).**
1. Pure `keys.ts`: `keyAction(key, state) → {select n | bump | recall | serve | page ±1 | none}` plus
   `nextState`. Default map: `1`–`9` select the nth visible ticket, `Enter`/`Space` bump the selected one (station bump
   when the screen has a station, else course bump), `R` recall the last thing this screen bumped, `S` served (expo
   only), `←`/`→` page, `Home` first page. USB bump bars are HID keyboards that send these keys out of the box, so no
   driver. The map is data, so a later setting can remap it.
2. Selection is by course id, not position: when an event adds or removes a ticket, the same ticket stays selected;
   if it leaves the board, the selection moves to the ticket now at that position (never lost, never jumps to 1).
3. Recall uses a per-screen stack of the last 10 bumps (course id + station), so R undoes in order, like Toast.
4. Keys are ignored while focus is in a form field (station picker, pairing code) so typing still works.
5. Visible focus ring on the selected ticket (3 px, high contrast, not colour alone: also a "▶" marker and
   `aria-current`).

RED (`keys.test.ts`): each default key; select survives an insert before it and a removal of itself; bump with and
without a station; R twice recalls two bumps in reverse order; R on an empty stack does nothing; keys inside an input
are ignored; paging clamps at both ends.

**K6b — layouts, density, per-device settings (backend + web, one Flyway migration).**
1. `kds_device_settings(device_id pk → device, layout 'GRID'|'RAIL', density 'S'|'M'|'L', high_contrast bool,
   version)`; `GET/PUT /api/v1/kds/settings` scoped to the calling device, optimistic `version`. Server-stored so a
   swapped tablet keeps its look after re-pairing to the same device record.
2. `grid`: CSS grid auto-fill, min column width by density. `rail`: horizontal fixed-height columns; a ticket taller
   than a column continues in the next one with a "cont." header (pure `splitTicket(lines, rowsPerColumn)`).
3. 64 px minimum touch targets at every density; high-contrast theme as a token set (AA 7:1 for text on tickets).
4. Checked at 1080p and 4K in the browser pane.

RED: `SettingsIT` (default when none, round trip, another device's settings untouched, stale version → 409, a
revoked device → 401); `layout.test.ts` (`splitTicket` keeps allergen row and note with the first part, never splits
one line's modifiers across columns, empty ticket).

Open questions for the user: 1) is R = "recall last bump" right, or should R recall the selected ready ticket?
2) Is a server-stored per-device setting worth a migration now, or keep K6b in browser storage for a first cut?

**K6a done 2026-11-29** (user's go-ahead; R = recall last bump, as drafted). Audit fixed: Enter/Space on a focused
button now press that button (keyboard and screen-reader users), a held key acts once, Enter/S act only on a ticket on
the visible page and paging selects the new page's first ticket, R keeps its entry when the bump's event has not
arrived yet and the Recall button clears its entry, changing station clears the selection, the slot marker is hidden
from screen readers with a "Key n, selected" text instead.

**K6a browser check 2026-11-30** (production build against a throwaway mock API, 12 tickets; no real bump bar yet).
Worked: key badges 1–9 on page 1 only, digit select, R recall, S serve on expo, arrow paging, Home. Two bugs found and
fixed (RED first): (1) a bumped ticket turns READY and sorts to the end, off the page, and the selection followed it,
so the next Enter did nothing; it now hands the selection to the ticket in its place. (2) A fast Enter, Enter bumped
the same ticket twice (second got a 409) before its event arrived; Enter now moves the selection to the next ticket at
once. The selection ring is wider so it shows over a late ticket's red outline. Note for local runs: the Vite dev server's
inline styles are blocked by index.html's CSP (`style-src 'self'`), so check styling with `vite build` + `vite preview`.

**K6b built 2026-11-30** (user's go-ahead; server-stored as drafted). Endpoint is `GET/PUT /api/v1/kds/display`, not
`/kds/settings` as drafted: that path already serves the K1 timers. Migration V34 `kds_device_display` (no row = GRID, M,
normal contrast, version 0; PUT with the stored version, 409 STALE_VERSION otherwise). Web: a Display panel (Grid/Rail,
Small/Medium/Large, High contrast); density sets the root font size so every rem scales; 64 px buttons on the kitchen
screen; high contrast is a token set (black/white/yellow). Rail columns are top-aligned at natural height, and a ticket
taller than the screen continues in a "cont." column (Bump stays on the numbered first part). Browser check at 1080p and 4K: settings
survive a reload; fixed in passing: the 1600 px page cap wasted a 4K screen, and visually-hidden key text in off-screen
rail columns made the page scroll sideways. The LAN hub has no display endpoint yet, so hub screens keep the defaults.
Audit fixed: high-contrast late header now light red on black (white on red was under 7:1); the rail pads its scroll
box so the selection ring and late outline are not clipped; the panel uses aria-disabled while saving (a disabled
fieldset dropped keyboard focus) and its radio groups take arrow keys with one tab stop; the first rail part is never
empty; Bump sits on the numbered first part.

### 10.8 K7 and K8 — detailed draft (pending approval)

**Dependency first.** K7 prints from the Android hub (`android-pos/.../hub/HubServer.kt`, `HubForegroundService.kt`),
which today has no stations or tasks (K2b, waiting on the POS-UI session). So K7 splits:

**K7a — ESC/POS renderer (pure Kotlin, no I/O, can start now).** `EscPos.render(ticket, width=42|48): ByteArray`:
init `ESC @`, double-height table + course, `RUSH`/`VIP` reversed, every line `qty × name`, modifiers indented with their
highlight as a text marker (`»`, `‼`, `◆`, as on screen), note in quotes, allergens as a boxed `*** ALLERGY: … ***` block
at the top and on the line, cut `GS V 66 0`. Code page CP437 with a transliteration table (é→e) so no printer prints `?`.
RED (`EscPosTest`): exact bytes for a golden ticket; allergen block before the lines; long names wrap at the width
without splitting a word; non-ASCII transliterated; empty modifiers print nothing.

**K7b — printer jobs on the hub (after K2b).** `kitchen_printer` rows sync down to the hub. `PrintPolicy(mode,
lastHeartbeat, now)`: `ALWAYS` → print on fire; `FALLBACK` → print when that station's screens have all missed 2
heartbeats (≥ 10 s), and then also print anything fired during the gap that is not yet bumped; `OFF` → never. Dedupe by
(task id, task version) in a Room table so a hub restart never reprints. Raw TCP 9100 with a 3 s connect timeout, 2
retries, then a POS banner "Grill printer offline". RED: fake clock + fake socket — prints < 5 s after the second missed
heartbeat, no reprint after restart, bumped tasks never print, ALWAYS prints once per fire.

**K8 — fire by prep time (backend + KDS, one migration).** `menu_item.prep_s`; on course fire, each task's
`fire_at = fired_at + (maxPrep − itemPrep)` and stays `WAITING` until then (a scheduler releases it; the KDS shows it
greyed with "starts in 2:10"). Expo fire = the existing course FIRE. RED (`PrepFireIT`, fake `Clock` bean): the longest
item starts at once, a 4-min item on a 10-min course starts 6 min later, released within 1 s of `fire_at`, held/unfired
course never releases, recall does not reset `fire_at`, a null `prep_s` means "start now".

**K7a done 2026-11-30** (Session Manager's go-ahead; local only). `android-pos/.../kitchen/EscPos.kt`: own print
model (PrintTicket/PrintLine) so it does not touch `HubServer.kt` while K2b is open. Markers on paper are ASCII:
BOLD `>`, RED `!!` (bold), BLUE `*`, plain `-` (the screen's `»‼◆` are not in every printer font). Audit fixed: zero/negative
qty lines skipped, blank allergens and notes dropped, a wrapped ticket allergen block hangs under the list, "Course n"
never split from its number, one `?` per emoji. Known nit: quotes inside a note print as-is (`""no sugar""`). Local
build note: in this deep worktree `:web-kds-qr:npmCi`/`webBuild` fail on Windows path length; Android checks ran with
`-x :web-kds-qr:npmCi -x :web-kds-qr:webBuild` and a freshly built `web-kds-qr/dist` (gitignored) copied in.

**K8 built 2026-11-30** (Session Manager's go-ahead; local only). Migration V35 (`menu_item.prep_s`,
`kitchen_task.fire_at`). On a course's first fire each task gets `fire_at = fired_at + (max prep − own prep)` (null
prep = start now); only due tasks start; `KitchenRelease` (`@Scheduled` every 1 s, per course under `for update skip
locked`) starts the rest and publishes the ticket. Hold pauses, refire and recall keep `fire_at`; expo bump finishes
waiting items too. Tickets carry `tasks[].startsAt`; the KDS greys a waiting item with "Starts in m:ss". Not built:
"Start now" for a waiting item (open question 2), and a back-office field to set `prep_s` (set in the database for now).

**Prep-time field parked 2026-11-30:** there is no manager / back-office login on this branch (device tokens only;
admin auth is B9 on slice-15/admin-auth). A device-token PUT would let any KDS or POS change menu prep times, so the
field goes on top of B9's admin auth (or to the back-office session).

**K9 built 2026-11-30** (local only). V36 `kitchen_capacity(items_per_15m, orders_per_15m, base_quote_min=15)`. Pure
`domain.kitchen.KitchenLoad`: every full 15-min bucket of fired, not-done work (items by qty, or orders, whichever is
stricter) adds 15 min to the quote and moves `delayUntil` 15 min out; no capacity = always accept at the base quote.
`GET /api/v1/kitchen/load` (device token) and a `kitchen` SSE topic (staff streams only), published every 5 s only when
items/orders/quote/accept change (`squaretoast.kitchen.load.publish`, off in integration tests). Guest-online owns the
guest-facing quote and pause; capacity is set in the database until the back office has admin auth. Not built: the
plan's per-station `{open, late, avgCookS}` in the topic (K10 has the cook-time data).

**K10 built 2026-11-30** (local only). Pure `domain.kitchen.SpeedStats` (count, avg rounded half up, nearest-rank
p50/p90, late at or past the location's K1 late time; whole seconds, no floating point) and `Daypart` (05–11 breakfast,
11–16 lunch, 16–22 dinner, else late night, on the location's time zone). `kds.SpeedOfService.report(location, from,
to)`: tickets by first fire; fire→ready uses the last READY (recall counts in full); ready→served; by daypart and channel;
cook time per station (first COOKING to last DONE). No HTTP endpoint yet: the back-office report needs admin auth (B9).
Hub events merge once K2b syncs them (idempotent by hub seq is K2b's job).

**K9/K10 audit fixed:** voided orders left out of load and speed; V37 adds `kitchen_task_event.by_station` (station
cook time counts only tasks whose last finish was the station's own bump, not expo or the course) and indexes on
`course_transition(course_id, to_state, at)`, `orders(location_id)`, `course(fired_at)`; per-station late time for cook
stats; a passed `delayUntil` is republished. Known: the 5 s publisher runs one load query per busy location per
instance (fine now; a grouped query or leader lock when locations grow).

**Migration numbers (2026-11-30):** kds-ops migrations are V31–V37 (K1 timers, K3 tasks, K4 flags, K6b display, K8 prep
fire, K9 capacity, K9/K10 indexes), renumbered locally to sit after slice-15/admin-auth (up to V22) with room to spare.

Open questions: 1) Start K7a now while K2b waits? (done: yes) 2) For K8, should a cook be able to start a waiting item early (tap
"Start now")? Toast allows it; the draft says yes, logged as an early start.

### 10.9 K7b and K11 — detailed draft (pending approval, 2026-12-01)

**Checked on slice-15/admin-auth (read only):** its migrations now run to **V25** (B11 tips), still below our V31.
Admin endpoints there use `AdminAccess` + `Permission` (closed enum, mirrored by a check constraint), `If-Match`
versions, foreign ids → 404 before 403, and `AuditLog.record`. Catalog publish (B7) copies `catalog_item` into each
store's `menu_item` by named columns, so a prep time set only on `menu_item` survives publish but is lost to the
catalog; it belongs on the catalog item and is copied by publish.

**K7b — printer jobs on the hub (starts after K2b lands Room v6).** Pure parts first, I/O last:
1. `PrintPolicy.decide(mode, stationScreensLastSeen, now, task)` → `PRINT | SKIP` (pure). RED: `ALWAYS` prints a fired
   task once; `FALLBACK` prints only when every screen of the station is ≥ 10 s silent (2 × 5 s heartbeats), then
   back-prints tasks fired during the gap and not bumped; `OFF` never; a station with no screens counts as down;
   a bumped or voided task never prints; a held course never prints.
2. `PrintDedupe` (Room table `print_job(task_id, task_version, printed_at)`, Room v7). RED: same (task, version)
   prints once across a hub restart (in-memory Room); a recall bumps the version and reprints with "RECALL" on top.
3. `RawPrinter` (TCP 9100, 3 s connect, 2 retries with 1 s back-off, injected socket factory). RED with a fake
   socket: bytes equal `EscPos.render`; a refused connect retries twice then raises `PrinterOffline(name)`;
   no SAD/PAN can reach it (print model has no payment fields; ArchUnit rule: `kitchen` package may not import
   payment classes).
4. Wiring in `HubForegroundService`: a single-thread print queue (never blocks the SSE hub), banner event
   `printer_offline` to POS screens. RED: fake clock — prints < 5 s after the second missed heartbeat (plan §8).
Needs from others: K2b (stations, tasks on the hub), `kitchen_printer` rows from the cloud (new table V38:
`id, location_id, station_id, name, host, port default 9100, width 42|48, mode ALWAYS|FALLBACK|OFF, version`),
set by the back office (K11c). Open: impact printers (TM-U220) need red ink via `ESC r 1` — add to `EscPos`
as an option, default off.

**K11 — kitchen settings in the back office (starts after B9 admin auth is on main).** The three parked pieces,
each a thin slice under admin auth, none on device tokens:
- **K11a — prep time.** `catalog_item.prep_s` (0..7200, null = start now), copied to `menu_item.prep_s` by publish.
  `PATCH /admin/catalog/items/{id}` accepts `prepS` with `MENU_EDIT`; audit entry. RED: set → publish → K8 uses it;
  out of range 400; without `MENU_EDIT` 403; foreign item 404; publish without the field leaves the store value.
- **K11b — kitchen capacity and late times.** `GET/PUT /admin/locations/{id}/kitchen` → `{itemsPer15m,
  ordersPer15m, baseQuoteMin, warnAfterS, lateAfterS, stations:[{id, warnAfterS, lateAfterS}]}` (writes
  `kds_alert_policy`) with `LOCATION_EDIT`, `If-Match` version (add `version` to `kitchen_capacity`), audit.
  Publishes `kitchen` once on save so quotes move at once. RED: 409 stale, 400 on 0 or negative caps (null = no
  cap), 400 when late ≤ warn (the table's own check), 403/404 as above, a save republishes the load.
- **K11c — printers.** CRUD on `kitchen_printer` (V38) with `LOCATION_EDIT`; host must be a private LAN address
  (RFC 1918 / link-local) so the hub never prints to the internet. RED: public IP 400, width other than 42/48 400.
- **K11d — speed report.** `GET /admin/locations/{id}/kitchen/speed?from&to` → `SpeedReport` with `REPORTS_SALES`
  (or a new `REPORTS_KITCHEN` — open question); range ≤ 92 days; times in the location's zone. RED: 403 without
  the permission, other merchant 404, range too long 400, empty range all zeros.
Migrations: V38 printers, V39 capacity version + catalog prep. Back-office screens are the back-office session's job;
hand-over note goes to the shared folder when K11 starts.

**K7b pure parts built 2026-12-01** (Session Manager's go-ahead; local only, on this branch). `kitchen/PrintJobs.kt`
(mode, FALLBACK gap back-print, ledger claim and `release` after a failed print), `kitchen/RawPrinter.kt` (TCP 9100,
3 s connect, 2 retries, a failed close after a good write is not a resend, literal private addresses only: ASCII digits,
no leading zeros, a real IPv6 parse), `RECALL` header in `EscPos`. `PrintTask.version` is the print version (1 + recall
count), not the task's row version, so starting to cook never reprints; the hub wiring (after K2b) must pass that.
Not built until K2b: Room ledger (v7), the print queue in `HubForegroundService`, the POS "printer offline" banner,
syncing `kitchen_printer` rows down to the hub.

**K11 built 2026-12-01 on local branch `claude/kds-k11`** = slice-15/admin-auth + this branch merged, not pushed
(that branch is untouched). V38 (`catalog_item.prep_s`, `kitchen_capacity.version`, `kitchen_printer`).
`PUT /admin/catalog/items/{id}/prep-time` (MENU_EDIT, If-Match; null = start now; publish copies it, so the catalog
owns prep time: a value set straight in a store's database row is replaced on the next publish of that item);
`GET/PUT /admin/locations/{id}/kitchen` (LOCATION_EDIT, If-Match; station list replaces all overrides; a changed quote
reaches screens through the K9 publisher within 5 s, no extra publish on save); printers CRUD (LOCATION_EDIT,
LAN-only hosts, width 32/42/48); `GET /admin/locations/{id}/kitchen/speed` (REPORTS_SALES, the user's choice;
range ≤ 92 days). Printers: names unique per store ignoring case (409), at most 20 per store (422; the store row is locked while counting).

Open questions: 3) K11d — answered 2026-12-01: reuse `REPORTS_SALES`, no new permission. 4) K7b — should `FALLBACK` also print when the whole hub loses the cloud but screens are fine? Draft: no;
screens on the LAN are the source of truth.

### 10.6 (continued) K5 test lists and audit notes

**RED tests (K5b)** — `KdsIT`: held list on the board (order, state, lines, location scoping), fire moves a course out
of it, a void empties it, a new order's held course reaches the stream. `GuestQrIT`: a guest order is not held work
until accepted. Web: `board.test.ts` held map in snapshot and events; `allday.test.ts` fired/held counts per station
and a held course moving into the fired count.

**RED tests first (K5a)** — `allday.test.ts`: totals across fired tickets without ready ones; station filter and
bumped work; expo rule; modifier grouping regardless of pick order; a served event drops the count; empty board.

**Audit notes (2026-11-28).** The station rule matches `ticketsFor`. Fixed: qty-0 lines made a "0 Burger" row (now
skipped); the grouping button changed its label while also using `aria-pressed` (now a fixed label). Added pins for
hub lines with no tasks, a line with tasks at two stations, waiting work and a repeated modifier (these passed before
the fix). Left on purpose: no live region on the panel, since a busy kitchen would make a screen reader talk
non-stop. The ticket list itself has none either.
