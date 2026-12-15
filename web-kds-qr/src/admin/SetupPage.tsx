import { useEffect, useRef, useState } from 'preact/hooks';
import { SetupFlow, setupError, takeSetupToken } from './setup';

/** The one-time setup link: set (or prove) a password, add the authenticator app, save the recovery codes. */
export function SetupPage({ go }: { go: (path: string) => void }) {
  const flow = useRef<SetupFlow | null>(null);
  const [, setTick] = useState(0);
  const [error, setError] = useState<string | null>(null);
  const [missing, setMissing] = useState(false);
  const [name, setName] = useState('');
  const [password, setPassword] = useState('');
  const [code, setCode] = useState('');
  const [saved, setSaved] = useState(false);
  const [busy, setBusy] = useState(false);
  const refresh = () => setTick((t) => t + 1);

  useEffect(() => {
    const token = takeSetupToken(window.location, window.history);
    if (token === null) {
      setMissing(true);
      return;
    }
    flow.current = new SetupFlow((url, init) => window.fetch(url, init), token);
    flow.current.start().then(refresh, (e: unknown) => setError(setupError(e)));
  }, []);

  const f = flow.current;
  if (missing) {
    return (
      <main class="narrow">
        <h1>Set up your account</h1>
        <p>This page needs the full setup link. Open the link from your email or message again.</p>
      </main>
    );
  }
  if (f === null || f.step === 'start') {
    return <main class="narrow">{error ? <p class="error" role="alert">{error}</p> : <p class="muted">Loading…</p>}</main>;
  }
  if (f.step === 'codes') {
    return (
      <main class="narrow">
        <h1>Save your recovery codes</h1>
        <p>Each code signs you in once if you lose your phone. They will not be shown again.</p>
        <ul class="codes">{f.recoveryCodes.map((c) => <li key={c}><code>{c}</code></li>)}</ul>
        <label class="check"><input type="checkbox" checked={saved} onChange={(e) => setSaved(e.currentTarget.checked)} />I saved these codes somewhere safe</label>
        <button type="button" class="primary" disabled={!saved} onClick={() => go(f.acknowledge())}>Go to sign in</button>
      </main>
    );
  }
  const s = f.started;
  if (s === null) {
    return null;
  }
  const owner = s.kind === 'OWNER';
  const submit = async () => {
    setBusy(true);
    setError(null);
    try {
      await f.finish(owner ? name.trim() : '', password, code.trim());
      setPassword('');
      refresh();
    } catch (e) {
      setError(setupError(e));
    } finally {
      setBusy(false);
    }
  };
  return (
    <main class="narrow">
      <h1>Set up your account</h1>
      <p>For <strong>{s.email}</strong></p>
      <h2>1. Add the sign-in code app</h2>
      <p>On your phone, <a href={s.otpauthUri}>open this link in your authenticator app</a>, or type this key into it:</p>
      <p><code class="secret">{s.secret.replace(/(.{4})/g, '$1 ').trim()}</code></p>
      <h2>2. {owner ? 'Choose your name and password' : 'Confirm it is you'}</h2>
      <form onSubmit={(e) => { e.preventDefault(); void submit(); }}>
        {owner && <label>Your name<input required maxLength={100} autocomplete="name" value={name} onInput={(e) => setName(e.currentTarget.value)} /></label>}
        <label>{owner ? 'New password (12 or more characters)' : 'Your password'}
          <input type="password" required minLength={owner ? 12 : 1} maxLength={1024} autocomplete={owner ? 'new-password' : 'current-password'}
                 value={password} onInput={(e) => setPassword(e.currentTarget.value)} />
        </label>
        <label>6-digit code from the app
          <input required autocomplete="one-time-code" inputMode="numeric" pattern="[0-9]{6}" value={code} onInput={(e) => setCode(e.currentTarget.value)} />
        </label>
        {error && <p class="error" role="alert">{error}</p>}
        <button type="submit" class="primary" disabled={busy}>Finish setup</button>
      </form>
    </main>
  );
}
