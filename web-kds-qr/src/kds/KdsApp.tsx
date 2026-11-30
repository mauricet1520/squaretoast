import { useEffect, useMemo, useRef, useState } from 'preact/hooks';
import { ApiError, call, store } from '../shared/api';
import { type CourseAction, type CourseState } from '../shared/course';
import { allDay, type AllDayGroup } from './allday';
import { Bell } from './bell';
import { applyEvent, emptyBoard, fromSnapshot, sortForBoard, stationChips, stationWork, ticketsFor, type Allergen, type Board, type Highlight, type Ticket, type TicketLine } from './board';
import { firstFire, fromHubEvent, type HubEvent } from './hub';
import { lineStartsAt, lineWaiting, startsIn } from './prep';
import { DEFAULT_DISPLAY, parseDisplay, railRows, splitTicket, type Display } from './layout';
import { PAGE_SIZE, afterBump, bumpFor, dropBump, keyCommand, onPage, pageFrom, pushBump, reselect, takeRecall, type BumpEntry } from './keys';
import { takePairingToken } from './pairing';
import { ReconnectingStream } from './stream';
import { ageBand, ageSeconds, formatAge, lateBell, policyFor, skewMs, timersKey, type AgeBand, type BandSnapshot, type KdsSettings } from './timers';

/** K4: allergens are a red row with an icon and the words, never colour alone. */
function AllergenRow({ allergens, label }: { allergens: Allergen[] | undefined; label: string }) {
  if (allergens === undefined || allergens.length === 0) return null;
  return (
    <div class="allergens" role="note" aria-label={label}>
      <span aria-hidden="true">⚠</span> ALLERGY: {allergens.map((a) => a.label).join(', ')}
    </div>
  );
}

/** Each highlight has its own marker, so red and blue differ by more than colour. */
const MARK: Record<Highlight, string> = { NONE: '', BOLD: '» ', RED: '‼ ', BLUE: '◆ ' };

/** Modifiers with their kitchen highlight; older payloads have names only. */
function Mods({ line }: { line: TicketLine }) {
  const opts = line.options ?? line.modifiers.map((name) => ({ name, highlight: 'NONE' as const }));
  if (opts.length === 0) return null;
  return (
    <div class="mods">
      {opts.map((o, i) => (
        <span key={i} class={o.highlight === 'NONE' ? undefined : `hl hl-${o.highlight.toLowerCase()}`}>
          {i > 0 ? ', ' : ''}{MARK[o.highlight]}{o.name}
        </span>
      ))}
    </div>
  );
}

/**
 * A radio group of buttons: one tab stop, arrow keys move and pick (the ARIA radiogroup pattern). Arrow keys stop
 * here so they do not also page the board.
 */
function RadioRow<V extends string>({ label, value, options, busy, onPick }:
  { label: string; value: V; options: [V, string][]; busy: boolean; onPick: (v: V) => void }) {
  const refs = useRef<(HTMLButtonElement | null)[]>([]);
  const onKeyDown = (e: KeyboardEvent, i: number) => {
    const step = e.key === 'ArrowRight' || e.key === 'ArrowDown' ? 1 : e.key === 'ArrowLeft' || e.key === 'ArrowUp' ? -1 : 0;
    if (step === 0) return;
    e.preventDefault();
    e.stopPropagation();
    const next = (i + step + options.length) % options.length;
    refs.current[next]?.focus();
    if (!busy) onPick(options[next]![0]);
  };
  return (
    <div class="chips" role="radiogroup" aria-label={label}>
      {options.map(([v, text], i) => (
        <button key={v} ref={(el) => { refs.current[i] = el; }} role="radio" aria-checked={value === v} aria-disabled={busy}
          tabIndex={value === v ? 0 : -1} onKeyDown={(e) => onKeyDown(e, i)} onClick={() => { if (!busy && value !== v) onPick(v); }}>
          {text}
        </button>
      ))}
    </div>
  );
}

/** `held` (K5b) is absent from older servers. */
type Snapshot = { lastSeq: number; serverTime: string; tickets: Ticket[]; held?: Ticket[] };

const TOKEN_KEY = 'kds.deviceToken';
const local = store('local');

/** Actions the kitchen takes. Firing and un-firing belong to the POS. */
const KITCHEN: Record<CourseState, CourseAction[]> = { HOLD: [], FIRED: ['BUMP'], READY: ['RECALL', 'SERVE'], SERVED: [] };
const LABEL: Record<CourseAction, string> = { FIRE: 'Fire', UNFIRE: 'Hold', BUMP: 'Bump', RECALL: 'Recall', SERVE: 'Served' };

type Mode = { kind: 'cloud'; token: string } | { kind: 'hub'; token: string };

function detectMode(): Mode | null {
  const pair = takePairingToken(window.location.href, store('session'), (u) => window.history.replaceState(null, '', u));
  if (pair !== null) {
    return { kind: 'hub', token: pair };
  }
  const token = local.getItem(TOKEN_KEY);
  return token === null ? null : { kind: 'cloud', token };
}

export function KdsApp() {
  const [mode, setMode] = useState<Mode | null>(() => detectMode());
  if (mode === null) {
    return <Enroll onEnrolled={(token) => setMode({ kind: 'cloud', token })} />;
  }
  return <Kitchen mode={mode} onSignedOut={() => { local.removeItem(TOKEN_KEY); setMode(null); }} />;
}

function bytesToBase64(buf: ArrayBuffer): string {
  let s = '';
  for (const b of new Uint8Array(buf)) {
    s += String.fromCharCode(b);
  }
  return btoa(s);
}

function Enroll({ onEnrolled }: { onEnrolled: (token: string) => void }) {
  const [code, setCode] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  async function submit(e: Event) {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      // A device key, as a POS has. The private half is non-extractable and never leaves this browser.
      const keys = await crypto.subtle.generateKey({ name: 'ECDSA', namedCurve: 'P-256' }, false, ['sign']);
      const spki = bytesToBase64(await crypto.subtle.exportKey('spki', keys.publicKey));
      const r = await call<{ deviceToken: string }>('/devices/enroll', {
        body: { code: code.trim(), publicKeySpki: spki, label: 'Kitchen display' },
      });
      local.setItem(TOKEN_KEY, r.deviceToken);
      onEnrolled(r.deviceToken);
    } catch (err) {
      setError(err instanceof ApiError && err.status === 400 ? 'That code is not valid or has expired.' : 'Could not reach the server.');
    } finally {
      setBusy(false);
    }
  }

  return (
    <main class="narrow">
      <h1>Kitchen display</h1>
      <p>Enter the enrollment code from the manager's screen to connect this display.</p>
      <form onSubmit={submit}>
        <label>
          Enrollment code
          <input value={code} onInput={(e) => setCode(e.currentTarget.value)} autocomplete="off" required />
        </label>
        <button disabled={busy || code.trim() === ''}>Connect</button>
      </form>
      {error && <p role="alert" class="error">{error}</p>}
    </main>
  );
}

function Kitchen({ mode, onSignedOut }: { mode: Mode; onSignedOut: () => void }) {
  const [board, setBoard] = useState<Board>(emptyBoard);
  const [station, setStation] = useState<string | null>(null);
  const [allDayOn, setAllDayOn] = useState(false);
  const [allDayGroup, setAllDayGroup] = useState<AllDayGroup>('item');
  const [connected, setConnected] = useState(false);
  const [awaiting, setAwaiting] = useState<string[]>([]);
  const bell = useMemo(() => new Bell(() => new AudioContext()), []);
  const [shiftStarted, setShiftStarted] = useState(false);
  const [settings, setSettings] = useState<KdsSettings | null>(null);
  const [skew, setSkew] = useState(0);
  const [now, setNow] = useState(() => Date.now());
  const lastBandsRef = useRef<BandSnapshot>({ key: '', bands: new Map() });
  const boardRef = useRef(board);
  boardRef.current = board;
  const rungRef = useRef(new Set<string>());
  // K6a: keyboard / bump bar. Selection is a course id so events never move it to another ticket.
  const [selected, setSelected] = useState<string | null>(null);
  const [pageStart, setPageStart] = useState(0);
  const bumpsRef = useRef<BumpEntry[]>([]);
  const shownIdsRef = useRef<string[]>([]);
  const onKeyRef = useRef<(e: KeyboardEvent) => void>(() => {});

  // One clock tick a second drives every ticket timer.
  useEffect(() => {
    const id = window.setInterval(() => setNow(Date.now()), 1000);
    return () => window.clearInterval(id);
  }, []);

  useEffect(() => {
    if (mode.kind !== 'cloud') return;
    call<KdsSettings>('/kds/settings', { token: mode.token }).then(setSettings, () => setSettings(null));
  }, [mode]);

  // K6b: this screen's look, kept on the server per device (cloud only; the LAN hub shows the defaults).
  const [display, setDisplay] = useState<Display>(DEFAULT_DISPLAY);
  const [displayOpen, setDisplayOpen] = useState(false);
  const [displayNote, setDisplayNote] = useState<string | null>(null);
  const [savingDisplay, setSavingDisplay] = useState(false);
  const [viewportH, setViewportH] = useState(() => window.innerHeight);
  useEffect(() => {
    if (mode.kind !== 'cloud') return;
    call<unknown>('/kds/display', { token: mode.token }).then((r) => setDisplay(parseDisplay(r)), () => {});
  }, [mode]);
  useEffect(() => {
    const onResize = () => setViewportH(window.innerHeight);
    window.addEventListener('resize', onResize);
    return () => window.removeEventListener('resize', onResize);
  }, []);
  // Density scales every rem; contrast swaps the colour tokens. Both live on <html> so the whole page follows.
  useEffect(() => {
    const root = document.documentElement;
    root.dataset.density = display.density;
    if (display.highContrast) root.dataset.contrast = 'high';
    else delete root.dataset.contrast;
    return () => {
      delete root.dataset.density;
      delete root.dataset.contrast;
    };
  }, [display.density, display.highContrast]);

  async function saveDisplay(change: Partial<Omit<Display, 'version'>>) {
    if (mode.kind !== 'cloud' || savingDisplay) return;
    const next = { ...display, ...change };
    setDisplay(next); // show it at once; the server answer (or a reload on conflict) follows
    setDisplayNote(null);
    setSavingDisplay(true); // one save at a time, so the next one carries the version this one returns
    try {
      setDisplay(parseDisplay(await call<unknown>('/kds/display', { method: 'PUT', body: next, token: mode.token })));
    } catch (err) {
      const latest = parseDisplay(await call<unknown>('/kds/display', { token: mode.token }).catch(() => display));
      setDisplay(latest);
      setDisplayNote(err instanceof ApiError && err.status === 409
        ? 'Changed on another screen tab; showing the saved settings.'
        : 'Could not save the display settings.');
    } finally {
      setSavingDisplay(false);
    }
  }

  useEffect(() => {
    let stream: ReconnectingStream | null = null;
    let cancelled = false;
    let hubSeq = 0;

    const onCourse = (seq: number, t: Ticket) => {
      const next = applyEvent(boardRef.current, seq, t);
      if (firstFire(rungRef.current, t)) {
        bell.ring();
      }
      setBoard(next);
    };

    async function begin() {
      if (mode.kind === 'cloud') {
        let snapshot: Snapshot;
        try {
          snapshot = await call('/kds/board', { token: mode.token });
        } catch (err) {
          if (err instanceof ApiError && err.status === 401) onSignedOut();
          return;
        }
        if (cancelled) return;
        setSkew(skewMs(snapshot.serverTime, Date.now()));
        setBoard(fromSnapshot(snapshot.tickets, snapshot.lastSeq, snapshot.held ?? []));
        stream = new ReconnectingStream({
          from: snapshot.lastSeq,
          ticket: async () => (await call<{ ticket: string }>('/kds/stream-tickets', { method: 'POST', body: {}, token: mode.token })).ticket,
          url: (ticket, last) => `/api/v1/kds/stream?ticket=${encodeURIComponent(ticket)}${last === null ? '' : `&lastEventId=${last}`}`,
          open: (url) => new EventSource(url),
          topics: ['course', 'order'],
          // A revoked or re-enrolled display gets 401 for its ticket: sign out instead of retrying forever.
          giveUp: (err) => {
            const revoked = err instanceof ApiError && err.status === 401;
            if (revoked && !cancelled) onSignedOut();
            return revoked;
          },
          onEvent: (topic, seq, data) => {
            if (topic === 'course') onCourse(seq, data as Ticket);
            if (topic === 'order') {
              const o = data as { orderId: string; table: string | null };
              setAwaiting((a) => [...a.filter((x) => x !== o.orderId), o.orderId]);
              bell.ring();
            }
          },
          onStatus: setConnected,
        });
      } else {
        // The hub sends a snapshot on every connect, all at its current seq, then live events. Number them locally.
        stream = new ReconnectingStream({
          ticket: async () => mode.token,
          url: (token) => `/api/v1/stream?token=${encodeURIComponent(token)}`,
          open: (url) => new EventSource(url),
          topics: ['course'],
          onEvent: (_topic, _seq, data) => {
            const { ticket, hubTime } = fromHubEvent(data as HubEvent);
            if (hubTime !== null) setSkew(skewMs(hubTime, Date.now()));
            onCourse(++hubSeq, ticket);
          },
          onStatus: (up) => {
            if (up) {
              hubSeq = 0;
              setBoard(emptyBoard());
            }
            setConnected(up);
          },
        });
      }
      await stream.start();
    }

    void begin();
    return () => {
      cancelled = true;
      stream?.stop();
    };
  }, [mode]);

  async function act(t: Ticket, action: CourseAction) {
    try {
      if (mode.kind === 'cloud') {
        await call(`/courses/${encodeURIComponent(t.courseId)}/transitions`, { body: { action, expectedFrom: t.state }, token: mode.token });
      } else {
        await call(`/course/${encodeURIComponent(t.courseId)}/transition`, { body: { action }, token: mode.token });
      }
    } catch (err) {
      await resyncOnConflict(err);
    }
  }

  /** K3: this screen's station bumps or recalls its own part of the course (cloud only; the hub has no tasks yet). */
  async function actAtStation(t: Ticket, stationId: string, action: 'BUMP' | 'RECALL') {
    if (mode.kind !== 'cloud') return;
    try {
      await call(`/courses/${encodeURIComponent(t.courseId)}/stations/${encodeURIComponent(stationId)}/${action === 'BUMP' ? 'bump' : 'recall'}`,
        { body: {}, token: mode.token });
    } catch (err) {
      await resyncOnConflict(err);
    }
  }

  /** Someone else moved it first; the stream brings the current state, a fresh board makes sure. */
  async function resyncOnConflict(err: unknown) {
    if (err instanceof ApiError && err.status === 409 && mode.kind === 'cloud') {
      const snap = await call<Snapshot>('/kds/board', { token: mode.token });
      setSkew(skewMs(snap.serverTime, Date.now()));
      setBoard(fromSnapshot(snap.tickets, Math.max(snap.lastSeq, boardRef.current.lastSeq), snap.held ?? []));
    }
  }

  const stations = [...new Set([...board.tickets.values()].flatMap((t) =>
    t.lines.flatMap((l) => [l.station, ...(l.tasks ?? []).map((k) => k.station)])).filter((s): s is string => s !== null))].sort();
  const timers = policyFor(settings, station);
  const bandOf = (t: Ticket): AgeBand => (t.state === 'FIRED' ? ageBand(ageSeconds(t.firedAt, now, skew), timers) : 'ok');
  const tickets = sortForBoard(ticketsFor(board, station), bandOf);
  const bands = new Map(tickets.map((t) => [t.courseId, bandOf(t)] as const));

  // A ticket that turns late rings once, so the line hears it without looking up (rules in timers.ts lateBell).
  const snapshot: BandSnapshot = { key: timersKey(settings, station), bands };
  useEffect(() => {
    if (lateBell(lastBandsRef.current, snapshot)) bell.ring();
    lastBandsRef.current = snapshot;
  });

  // K6a: when tickets come and go, the selection stays on its ticket (or the one now in its place).
  const ids = tickets.map((t) => t.courseId);
  const idsKey = ids.join(',');
  const start = pageFrom(pageStart, 0, tickets.length);
  useEffect(() => {
    setSelected((s) => reselect(shownIdsRef.current, ids, s, start));
    shownIdsRef.current = ids;
  }, [idsKey]);
  const cloud = mode.kind === 'cloud';

  /** Every bump, by button or key, goes on this screen's recall stack. */
  function bump(t: Ticket, e: BumpEntry) {
    bumpsRef.current = pushBump(bumpsRef.current, e);
    void (e.stationId === null ? act(t, 'BUMP') : actAtStation(t, e.stationId, 'BUMP'));
  }

  onKeyRef.current = (e: KeyboardEvent) => {
    const el = e.target instanceof HTMLElement ? e.target : null;
    const target = el === null ? null : { tagName: el.tagName, isContentEditable: el.isContentEditable, role: el.getAttribute('role') };
    const cmd = keyCommand(e, target);
    if (cmd === null) return;
    e.preventDefault(); // Space must not scroll the board
    // Enter and S act only on a ticket the cook can see on this page.
    const current = onPage(ids, selected, start) ? tickets.find((t) => t.courseId === selected) : undefined;
    const goToPage = (s: number) => {
      setPageStart(s);
      setSelected(tickets[s]?.courseId ?? null);
    };
    switch (cmd.kind) {
      case 'select': {
        const t = tickets[start + cmd.index];
        if (t !== undefined) setSelected(t.courseId);
        break;
      }
      case 'bump': {
        const entry = current === undefined ? null : bumpFor(current, station, cloud);
        if (current !== undefined && entry !== null) {
          bump(current, entry);
          setSelected(afterBump(ids, current.courseId));
        }
        break;
      }
      case 'recall': {
        const { entry, rest } = takeRecall(bumpsRef.current, (id) => board.tickets.has(id));
        const t = entry === null ? undefined : board.tickets.get(entry.courseId);
        if (entry === null || t === undefined) {
          bumpsRef.current = rest;
          break;
        }
        const ready = entry.stationId === null
          ? t.state === 'READY'
          : t.lines.flatMap((l) => l.tasks ?? []).filter((k) => k.stationId === entry.stationId).every((k) => k.state === 'DONE');
        // The bump's own event may not be here yet: keep the entry so a second R still works.
        if (!ready) break;
        bumpsRef.current = rest;
        if (entry.stationId !== null) void actAtStation(t, entry.stationId, 'RECALL');
        else void act(t, 'RECALL');
        break;
      }
      case 'serve':
        if (station === null && current?.state === 'READY') void act(current, 'SERVE');
        break;
      case 'page':
        goToPage(pageFrom(start, cmd.delta, tickets.length));
        break;
      case 'first':
        goToPage(0);
        break;
    }
  };
  useEffect(() => {
    const listener = (e: KeyboardEvent) => onKeyRef.current(e);
    window.addEventListener('keydown', listener);
    return () => window.removeEventListener('keydown', listener);
  }, []);
  // Bring the page's first ticket into view when the page changes.
  useEffect(() => {
    document.querySelector(`[data-slot="1"]`)?.scrollIntoView({ block: 'nearest' });
  }, [start]);

  return (
    <main>
      <header class="bar">
        <h1>Kitchen</h1>
        <span class={connected ? 'ok' : 'warn'}>{connected ? 'Live' : 'Reconnecting…'}</span>
        {mode.kind === 'hub' && <span class="muted">Local hub</span>}
        <label>
          Station{' '}
          <select value={station ?? ''} onChange={(e) => {
            // Another station's board: start fresh rather than land on whatever sits at the old position.
            setStation(e.currentTarget.value || null);
            setSelected(null);
            setPageStart(0);
          }}>
            <option value="">All</option>
            {stations.map((s) => <option key={s} value={s}>{s}</option>)}
          </select>
        </label>
        <button aria-pressed={allDayOn} onClick={() => setAllDayOn((v) => !v)}>All day</button>
        {cloud && (
          <button aria-expanded={displayOpen} aria-controls="kds-display" onClick={() => setDisplayOpen((v) => !v)}>Display</button>
        )}
        {!shiftStarted && (
          <button onClick={async () => { await bell.unlock(); setShiftStarted(bell.unlocked); }}>Start shift (enable sound)</button>
        )}
      </header>
      {cloud && displayOpen && (
        <section id="kds-display" class="display-panel" aria-label="Display settings for this screen">
          {/* aria-disabled, not disabled: a disabled button would drop keyboard focus after every change. */}
          <fieldset>
            <legend>Layout</legend>
            <RadioRow label="Layout" busy={savingDisplay} value={display.layout}
              options={[['GRID', 'Grid'], ['RAIL', 'Rail']]} onPick={(layout) => void saveDisplay({ layout })} />
          </fieldset>
          <fieldset>
            <legend>Text size</legend>
            <RadioRow label="Text size" busy={savingDisplay} value={display.density}
              options={[['S', 'Small'], ['M', 'Medium'], ['L', 'Large']]} onPick={(density) => void saveDisplay({ density })} />
          </fieldset>
          <fieldset>
            <legend>Contrast</legend>
            <button role="switch" aria-checked={display.highContrast} aria-disabled={savingDisplay}
              onClick={() => void saveDisplay({ highContrast: !display.highContrast })}>
              High contrast
            </button>
          </fieldset>
          {displayNote !== null && <p role="status" class="notice">{displayNote}</p>}
        </section>
      )}
      {awaiting.length > 0 && (
        <p class="notice" role="status">
          {awaiting.length} guest order{awaiting.length === 1 ? '' : 's'} waiting for staff to accept on the POS.
          <button class="link" onClick={() => setAwaiting([])}>Dismiss</button>
        </p>
      )}
      {allDayOn && (
        <aside class="allday" aria-label={`All day${station === null ? '' : ` at ${station}`}`}>
          <div class="allday-head">
            <h2>All day</h2>
            <button aria-pressed={allDayGroup === 'itemModifiers'}
              onClick={() => setAllDayGroup((g) => (g === 'item' ? 'itemModifiers' : 'item'))}>
              Split by modifiers
            </button>
          </div>
          {(() => {
            const rows = allDay(board, station, allDayGroup);
            return rows.length === 0 ? <p class="muted">Nothing cooking.</p> : (
              <ul>
                {rows.map((r) => (
                  <li key={r.key}>
                    {r.qty > 0 && <><span class="qty">{r.qty}</span>{' '}</>}{r.name}
                    {r.held > 0 && <span class="held">, {r.held} held</span>}
                    {r.modifiers.length > 0 && <div class="mods">{r.modifiers.join(', ')}</div>}
                  </li>
                ))}
              </ul>
            );
          })()}
        </aside>
      )}
      {tickets.length === 0 ? (
        <p class="empty">No tickets.</p>
      ) : (
        <ul class={`tickets ${display.layout === 'RAIL' ? 'rail' : 'grid'}`}>
          {tickets.flatMap((t, i) => {
            const slot = i >= start && i < start + PAGE_SIZE ? i - start + 1 : null;
            const isSelected = t.courseId === selected;
            const cls = `ticket ${t.state.toLowerCase()} age-${bands.get(t.courseId) ?? 'ok'}${isSelected ? ' selected' : ''}`;
            // Rail: a tall ticket continues in the next column; the grid keeps it whole.
            const parts = display.layout === 'RAIL' ? splitTicket(t, railRows(viewportH, display.density)) : [t.lines];
            return parts.map((lines, p) => {
              const first = p === 0;
              return (
            <li key={`${t.courseId}:${p}`} data-slot={first ? slot ?? undefined : undefined}
              aria-current={isSelected && first ? 'true' : undefined} class={first ? cls : `${cls} cont`}>
              {!first ? (
                <div class="ticket-head">
                  <strong>{t.table ?? 'No table'}</strong>
                  <span>cont.</span>
                </div>
              ) : (
              <div class="ticket-head">
                {slot !== null && <>
                  <span class="slot" aria-hidden="true">{isSelected ? '▶ ' : ''}{slot}</span>
                  <span class="visually-hidden">Key {slot}{isSelected ? ', selected' : ''}</span>
                </>}
                <strong>{t.table ?? 'No table'}</strong>
                {t.courseNo > 0 && <span>Course {t.courseNo}</span>}
                {(t.priority === 'RUSH' || t.priority === 'VIP') && <span class="priority">{t.priority}</span>}
                {t.state === 'FIRED' && t.firedAt !== null && (
                  <span class="timer" aria-label={bands.get(t.courseId) === 'late' ? 'Late' : undefined}>
                    {formatAge(ageSeconds(t.firedAt, now, skew) ?? 0)}
                  </span>
                )}
                <span class="state">{t.state === 'READY' ? 'Ready' : 'Cooking'}</span>
              </div>
              )}
              {first && <AllergenRow allergens={t.allergens} label="Allergies on this table's course" />}
              <ul class="lines">
                {lines.map((l) => {
                  // K8: an item that starts later by prep time is greyed with a countdown (text, not colour alone).
                  const starts = t.state === 'FIRED' ? lineStartsAt(l, station) : null;
                  const dim = starts !== null && lineWaiting(l, station); // only the name: notes and allergies stay full
                  return (
                  <li key={l.lineId}>
                    <AllergenRow allergens={l.allergens} label={`Allergies for ${l.name}`} />
                    <span class={dim ? 'item waiting' : 'item'}><span class="qty">{l.qty}×</span> {l.name}</span>
                    <Mods line={l} />
                    {l.note != null && <div class="note">“{l.note}”</div>}
                    {starts !== null && <div class="starts">Starts in {formatAge(startsIn(starts, now, skew))}</div>}
                  </li>
                  );
                })}
              </ul>
              {first && station === null && stationChips(t).length > 0 && (
                <ul class="chips" aria-label="Stations">
                  {stationChips(t).map((c) => (
                    <li key={c.station} class={c.done ? 'chip done' : 'chip'}>{c.done ? '✓ ' : ''}{c.station}</li>
                  ))}
                </ul>
              )}
              {/* Bump lives on the numbered first part, the one the cook taps; "cont." columns carry only food. */}
              {first && <div class="actions">
                {(() => {
                  const work = mode.kind === 'cloud' ? stationWork(t, station) : null;
                  if (work !== null) {
                    return work.action === 'BUMP'
                      ? <button onClick={() => bump(t, { courseId: t.courseId, stationId: work.stationId })}>Bump</button>
                      : <button onClick={() => {
                          bumpsRef.current = dropBump(bumpsRef.current, { courseId: t.courseId, stationId: work.stationId });
                          void actAtStation(t, work.stationId, 'RECALL');
                        }}>Recall</button>;
                  }
                  return KITCHEN[t.state].map((a) => (
                    <button key={a} onClick={() => {
                      if (a === 'BUMP') return bump(t, { courseId: t.courseId, stationId: null });
                      if (a === 'RECALL') bumpsRef.current = dropBump(bumpsRef.current, { courseId: t.courseId, stationId: null });
                      void act(t, a);
                    }}>{LABEL[a]}</button>
                  ));
                })()}
              </div>}
            </li>
              );
            });
          })}
        </ul>
      )}
    </main>
  );
}
