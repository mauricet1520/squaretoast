// A reset POS PIN is shown once. It lives only in this object while the dialog is open: never in a URL, storage,
// the console or app state that outlives the dialog.

type Requester = { request(method: string, path: string, body?: unknown): Promise<unknown> };

export class PinReveal {
  pin: string | null = null;
  error: string | null = null;
  busy = false;

  constructor(private readonly api: Requester, private readonly changed: () => void) {}

  async reset(employeeId: string): Promise<void> {
    this.busy = true;
    this.error = null;
    this.pin = null;
    this.changed();
    try {
      const r = (await this.api.request('POST', `/admin/employees/${encodeURIComponent(employeeId)}/pin`)) as { pin: string };
      this.pin = r.pin;
    } catch {
      this.error = 'That did not go through. Try again.';
    } finally {
      this.busy = false;
      this.changed();
    }
  }

  close(): void {
    this.pin = null;
    this.error = null;
    this.changed();
  }
}
