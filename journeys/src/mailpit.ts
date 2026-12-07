/**
 * Mailpit HTTP API client for `local` target.
 * Reads verification emails, ticket emails, and reset emails without touching real SMTP.
 */

export interface MailpitMessageSummary {
  ID: string;
  Subject: string;
  From: { Address: string; Name: string };
  To: Array<{ Address: string; Name: string }>;
  Created: string;
  Snippet: string;
}

export interface MailpitMessageDetail {
  ID: string;
  Subject: string;
  Text: string;
  HTML: string;
  To: Array<{ Address: string; Name: string }>;
}

export class MailpitClient {
  constructor(private readonly baseUrl: string) {}

  async listMessages(limit = 50): Promise<MailpitMessageSummary[]> {
    const res = await fetch(`${this.baseUrl}/api/v1/messages?limit=${limit}`);
    if (!res.ok) {
      throw new Error(`Mailpit listMessages failed: HTTP ${res.status} from ${this.baseUrl}`);
    }
    const data = (await res.json()) as { messages?: MailpitMessageSummary[] };
    return data.messages ?? [];
  }

  async getMessage(id: string): Promise<MailpitMessageDetail> {
    const res = await fetch(`${this.baseUrl}/api/v1/message/${encodeURIComponent(id)}`);
    if (!res.ok) {
      throw new Error(`Mailpit getMessage(${id}) failed: HTTP ${res.status}`);
    }
    return (await res.json()) as MailpitMessageDetail;
  }

  async waitForEmail(
    recipientEmail: string,
    opts: { subjectContains?: string; timeoutMs?: number; sinceIso?: string } = {},
  ): Promise<MailpitMessageDetail> {
    const timeoutMs = opts.timeoutMs ?? 25_000;
    const deadline = Date.now() + timeoutMs;
    const targetAddr = recipientEmail.toLowerCase();
    const subjectNeedle = opts.subjectContains?.toLowerCase();
    const sinceMs = opts.sinceIso ? Date.parse(opts.sinceIso) : 0;

    while (Date.now() < deadline) {
      const msgs = await this.listMessages(50);
      for (const m of msgs) {
        const toMatch = (m.To ?? []).some((t) => t.Address.toLowerCase() === targetAddr);
        if (!toMatch) continue;
        if (subjectNeedle && !m.Subject.toLowerCase().includes(subjectNeedle)) continue;
        if (sinceMs && Date.parse(m.Created) < sinceMs - 2000) continue;
        return this.getMessage(m.ID);
      }
      await new Promise((r) => setTimeout(r, 750));
    }
    throw new Error(
      `Timed out waiting for Mailpit email to ${recipientEmail}` +
        (opts.subjectContains ? ` (subject containing "${opts.subjectContains}")` : ''),
    );
  }

  extractLink(msg: MailpitMessageDetail, pattern: RegExp): string {
    const combined = `${msg.Text ?? ''}\n${msg.HTML ?? ''}`.replace(/&amp;/g, '&');
    const match = combined.match(pattern);
    if (!match) {
      throw new Error(`Could not find link matching ${pattern} in email "${msg.Subject}"`);
    }
    return match[0];
  }
}
