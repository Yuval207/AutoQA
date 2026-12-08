import { errors, type Locator, type Page, type Request } from 'playwright';
import { mkdir } from 'node:fs/promises';
import { STATUS_CODES } from 'node:http';
import * as path from 'node:path';
import type { ExpectedOutcome, StepResult, TestAction } from '../types.js';

type RecordedAction = Omit<TestAction, 'type'> & { type: TestAction['type'] | 'ASSERTION' };
type Check = { passed: boolean; expected: string; observed: string };
const statusCheck = /^status\s*(<=|>=|<|>|==|=)\s*(\d{3})$/i;
export const isHttpExpectation = (text: string) => /^HTTP 2xx$/i.test(text.trim()) || statusCheck.test(text.trim());

function displayUrl(raw: string): string {
  const url = new URL(raw);
  if (raw === 'about:blank') return raw;
  return url.protocol === 'http:' || url.protocol === 'https:' ? url.origin + url.pathname : url.protocol;
}

function diagnosticText(text: string): string {
  return text.replace(/https?:\/\/[^\s"'<>]+/gi, url => {
    try { return displayUrl(url); } catch { return '[unreadable URL]'; }
  })
    .replace(/\bBearer\s+\S+/gi, 'Bearer [redacted]')
    .replace(/((?:password|token|secret|api[_-]?key)\s*["']?\s*[:=]\s*["']?)[^\s,;"']+/gi, '$1[redacted]')
    .replace(/\s+/g, ' ').trim().slice(0, 400);
}

function httpStatus(status: number) {
  return `HTTP ${status}${STATUS_CODES[status] ? ` ${STATUS_CODES[status]}` : ''}`;
}

function explainStatus(status: number): string {
  if (status === 401) return ' The server requires authentication.';
  if (status === 403) return ' The server denied access to this resource.';
  if (status === 404) return ' The running server could not find this resource.';
  if (status >= 500) return ' The server could not complete the request.';
  return '';
}

function addEntry(entries: string[], line: string) {
  entries.push(line);
  if (entries.length > 20) entries.shift();
}

function describeError(error: unknown): string {
  const message = error instanceof Error ? error.message : String(error);
  if (/ECONNREFUSED|ERR_CONNECTION_REFUSED/i.test(message)) return 'The connection was refused; the server did not accept the request.';
  if (/ENOTFOUND|ERR_NAME_NOT_RESOLVED/i.test(message)) return 'The server name could not be resolved.';
  if (/timeout|timed out/i.test(message)) return 'The step did not finish before its time limit.';
  if (/target .*closed/i.test(message)) return 'The browser page closed before the step finished.';
  return diagnosticText(message.split('\n')[0]);
}

function escapeHtml(text: string): string {
  return text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
}

export class ActionExecutor {
  private consoleLogs: string[] = [];
  private requests = new WeakSet<Request>();
  private network: string[] = [];
  private api: { request: string; status: number; contentType: string; body: string } | null = null;
  // JavaScript dialogs opened during the whole scenario (used to detect script injection).
  private dialogs: string[] = [];
  private readonly screenshotDir: string;

  constructor(private readonly page: Page, private readonly baseUrl: string, artifactsDir: string, runId: string,
    private readonly apiBaseUrl = baseUrl) {
    this.screenshotDir = path.join(artifactsDir, runId);
    page.on('console', msg => {
      if (['error', 'warning'].includes(msg.type()) && !msg.text().includes('favicon.ico')) {
        addEntry(this.consoleLogs, `[${msg.type()}] ${diagnosticText(msg.text())}`);
      }
    });
    page.on('pageerror', error => addEntry(this.consoleLogs, `[page-error] ${diagnosticText(error.message)}`));
    page.on('dialog', dialog => {
      addEntry(this.dialogs, `${dialog.type()}: ${diagnosticText(dialog.message())}`);
      dialog.dismiss().catch(() => {});
    });
    page.on('request', req => {
      if (/^https?:/i.test(req.url()) && !req.url().includes('/favicon.ico')) this.requests.add(req);
    });
    page.on('response', res => {
      const req = res.request();
      if (this.requests.has(req) && res.status() >= 400) {
        addEntry(this.network, `${req.method()} ${displayUrl(res.url())} - ${httpStatus(res.status())}`);
      }
    });
    page.on('requestfailed', req => {
      if (this.requests.has(req)) {
        addEntry(this.network, `${req.method()} ${displayUrl(req.url())} - no response: ${diagnosticText(req.failure()?.errorText || 'request failed')}`);
      }
    });
  }

  async executeAction(action: TestAction, stepIndex: number, executionId: string, hasStatusAssertion = false): Promise<StepResult> {
    const start = Date.now();
    const target = action.target?.trim() || '';
    const here = () => displayUrl(this.page.url());
    // Assertions observe the immediately preceding action, not the entire scenario.
    if (action.type !== 'SCREENSHOT' && (!action.type.startsWith('ASSERT_') || this.api)) {
      this.requests = new WeakSet();
      this.consoleLogs = [];
      this.network = [];
      this.api = null;
    }
    let expected = `${action.type.toLowerCase()} "${target}"`;
    const record = (status: StepResult['status'], observed: string, screenshot?: string) =>
      this.record(stepIndex, action, start, executionId, status, expected, observed, screenshot);
    try {
      switch (action.type) {
        case 'NAVIGATE': {
          const url = this.resolveUrl(target || '/');
          expected = `Open ${displayUrl(url)}`;
          const res = await this.page.goto(url, { waitUntil: 'domcontentloaded', timeout: 30000 });
          await this.settlePage();
          const observed = `Browser opened ${here()}${res ? ` (${httpStatus(res.status())})` : ''}.`;
          return record(res && res.status() >= 400 ? 'FAILED' : 'PASSED', observed);
        }
        case 'CLICK':
        case 'SUBMIT':
        case 'FILL':
        case 'SELECT':
        case 'CHECK':
        case 'UNCHECK': {
          const verbs = { CLICK: 'Click', SUBMIT: 'Submit', FILL: 'Fill', SELECT: 'Select an option in', CHECK: 'Check', UNCHECK: 'Uncheck' };
          expected = `${verbs[action.type]} "${target}" on ${here()}`;
          if (!target) return record('ERROR', 'The test plan does not name a target for this action.');
          const locator = action.type === 'SUBMIT' && /form/i.test(target)
            ? this.page.locator('button[type="submit"], input[type="submit"]').first()
            : ['CLICK', 'SUBMIT'].includes(action.type)
              ? await this.resolveClickable(target)
              : this.resolveLocator(target, true);
          const options = { timeout: 10000 };
          switch (action.type) {
            case 'CLICK': case 'SUBMIT':
              await locator.click(options);
              await this.settlePage();
              break;
            case 'FILL': await locator.fill(action.value || '', options); break;
            case 'SELECT': await locator.selectOption(action.value || '', options); break;
            case 'CHECK': await locator.check(options); break;
            case 'UNCHECK': await locator.uncheck(options); break;
          }
          return record('PASSED', `Completed: ${expected}.`);
        }
        case 'ASSERT_TEXT':
        case 'ASSERT_VISIBLE':
        case 'ASSERT_URL': {
          const match = target || action.value || '';
          if (!match) return record('ERROR', 'The test plan does not specify what to check.');
          if (action.type === 'ASSERT_URL') {
            expected = `URL contains "${match}"`;
            return record(this.page.url().includes(match) ? 'PASSED' : 'FAILED', `Browser URL: ${here()}.`);
          }
          expected = action.type === 'ASSERT_TEXT' ? `See text "${match}"` : `See element "${match}"`;
          const found = await this.visible(action.type === 'ASSERT_TEXT' ? this.page.getByText(match) : this.resolveLocator(match));
          return record(found ? 'PASSED' : 'FAILED', `"${match}" was ${found ? 'visible' : 'not visible'} on ${here()}.`);
        }
        case 'SET_VIEWPORT': {
          const size = (action.value || target).match(/(\d{3,4})\s*[x×]\s*(\d{3,4})/i);
          expected = `Resize the browser viewport to ${action.value || target}`;
          if (!size) return record('ERROR', 'The viewport size must look like 375x667.');
          await this.page.setViewportSize({ width: Number(size[1]), height: Number(size[2]) });
          return record('PASSED', `Viewport is now ${size[1]}x${size[2]}.`);
        }
        case 'SCREENSHOT': {
          if (this.api) {
            expected = `Capture the response status for ${this.api.request}`;
            const observed = `${this.api.request} returned ${httpStatus(this.api.status)}.`;
            const name = await this.captureDiagnostics(`${executionId}_step_${stepIndex}_diagnostics.png`, stepIndex, expected, observed, this.network, this.consoleLogs);
            if (!name) return record('ERROR', 'The requested network capture could not be saved.');
            return record('PASSED', observed, name);
          }
          expected = `Capture the current view of ${here()}`;
          const name = `${executionId}_step_${stepIndex}.png`;
          await mkdir(this.screenshotDir, { recursive: true });
          await this.page.screenshot({ path: path.join(this.screenshotDir, name), fullPage: true });
          return record('PASSED', `Captured ${here()} as requested by the test.`, name);
        }
        case 'API_REQUEST': {
          const method = (action.value || 'GET').toUpperCase();
          const url = this.resolveApiUrl(target);
          const request = `${method} ${displayUrl(url)}`;
          expected = `Receive ${hasStatusAssertion ? 'an HTTP response' : 'a successful response'} from ${request}`;
          const res = await this.page.request.fetch(url, {
            method, failOnStatusCode: false, maxRedirects: 0, timeout: 15000,
            ...(method === 'GET' || method === 'DELETE' ? {} : { data: {} }),
          }).catch((error: unknown) => {
            addEntry(this.network, `${request} - no response: ${describeError(error)}`);
            throw error;
          });
          try {
            const status = res.status();
            const observed = `${request} returned ${httpStatus(status)}.`;
            const contentType = res.headers()['content-type']?.split(';')[0].trim().toLowerCase() || '';
            addEntry(this.network, `${observed}${contentType ? ` Content-Type: ${contentType}` : ''}`);
            this.api = { request, status, contentType, body: await res.text() };
            const passed = hasStatusAssertion || res.ok();
            return record(passed ? 'PASSED' : 'FAILED', observed + (passed ? '' : explainStatus(status)));
          } finally {
            await res.dispose();
          }
        }
        case 'CUSTOM':
          expected = action.description || 'Perform the manual step';
          return record('SKIPPED', 'This step needs a manual check; the worker did not execute it.');
        default:
          return record('ERROR', `The worker does not support action "${action.type}".`);
      }
    } catch (error: unknown) {
      if (error instanceof errors.TimeoutError && ['CLICK', 'SUBMIT', 'FILL', 'SELECT', 'CHECK', 'UNCHECK'].includes(action.type)) {
        return record('ERROR', `The browser could not interact with "${target}" on ${here()} within 10 seconds. Check whether it is visible and enabled.`);
      }
      return record('ERROR', describeError(error));
    }
  }

  async executeAssertions(outcomes: ExpectedOutcome[], stepIndexStart: number, executionId: string): Promise<StepResult[]> {
    const results: StepResult[] = [];
    for (const outcome of outcomes) {
      const start = Date.now();
      const step = stepIndexStart + results.length;
      const action: RecordedAction = { type: 'ASSERTION', target: outcome.description };
      try {
        const check = await this.checkOutcome(outcome.description.trim());
        results.push(await this.record(step, action, start, executionId, check.passed ? 'PASSED' : 'FAILED', check.expected, check.observed));
      } catch (error: unknown) {
        results.push(await this.record(step, action, start, executionId, 'ERROR', outcome.description, describeError(error)));
      }
      if (results[results.length - 1].status !== 'PASSED') break;
    }
    return results;
  }

  private async checkOutcome(description: string): Promise<Check> {
    if (!description) throw new Error('The test plan contains an empty expectation.');
    const api = this.api;
    if (isHttpExpectation(description)) {
      if (!api) return { passed: false, expected: description, observed: 'No API response was received for this check.' };
      const match = description.match(statusCheck);
      const n = Number(match?.[2]);
      const passed = !match ? api.status >= 200 && api.status < 300
        : ({ '<': api.status < n, '<=': api.status <= n, '>': api.status > n, '>=': api.status >= n, '=': api.status === n, '==': api.status === n })[match[1]] === true;
      const expected = match ? `HTTP status ${match[1]} ${n}` : 'a successful response (HTTP 200-299)';
      return { passed, expected: `${api.request} returns ${expected}`, observed: `${api.request} returned ${httpStatus(api.status)}.${passed ? '' : explainStatus(api.status)}` };
    }
    if (api) {
      if (/^JSON response$/i.test(description)) {
        const expected = `${api.request} returns JSON`;
        const details = `${api.request} returned ${httpStatus(api.status)} (${api.contentType || 'no content type'}).`;
        if (!/^application\/(?:[\w.-]+\+)?json$/.test(api.contentType)) {
          return { passed: false, expected, observed: `${details} The response was not served as JSON.` };
        }
        try {
          JSON.parse(api.body);
        } catch (error) {
          if (!(error instanceof SyntaxError)) throw error;
          return { passed: false, expected, observed: `${details} The body was not valid JSON.` };
        }
        return { passed: true, expected, observed: `${details} The response body was valid JSON.` };
      }
      const passed = api.body.toLowerCase().includes(description.toLowerCase());
      return { passed, expected: `Response contains "${description}"`, observed: `${api.request} returned ${httpStatus(api.status)}; the expected text was ${passed ? 'found' : 'not found'} in the response.` };
    }
    const url = new URL(this.page.url());
    const generic = await this.checkPageHealth(description, url);
    if (generic) return generic;
    const pathCheck = description.match(/^page path:\s*(\/\S*)$/i)
      || description.match(/(?:reaches|redirected to|navigates? to|remains on|stays on)\s+(\/\S*)$/i);
    if (pathCheck) {
      const passed = url.origin === new URL(this.baseUrl).origin && url.pathname === pathCheck[1];
      return { passed, expected: `Browser stays on ${pathCheck[1]}`, observed: `Browser ended at ${displayUrl(url.href)}.` };
    }
    const titleCheck = description.match(/^page title:\s*(.+)$/i);
    if (titleCheck) {
      const title = await this.page.title();
      return { passed: title === titleCheck[1], expected: `Page title is "${titleCheck[1]}"`, observed: `Title on ${url.pathname}: "${title}".` };
    }
    const marker = description.match(/^visible (heading|label):\s*(.+)$/i);
    if (marker) {
      const locator = marker[1].toLowerCase() === 'heading' ? this.page.getByRole('heading', { name: marker[2], exact: true })
        : this.page.getByText(marker[2], { exact: true }).and(this.page.locator('label'));
      const passed = await this.visible(locator);
      return { passed, expected: `See the ${marker[1]} "${marker[2]}"`, observed: `The ${marker[1]} "${marker[2]}" was ${passed ? 'visible' : 'not visible'} on ${displayUrl(url.href)}.` };
    }
    const text = description.match(/^visible text:\s*(.+)$/i)?.[1] || description.match(/["\u201c]([^"\u201d]+)["\u201d]/)?.[1] || description;
    const passed = await this.visible(this.page.getByText(text));
    return { passed, expected: `See "${text}" on the page`, observed: `"${text}" was ${passed ? 'visible' : 'not visible'} on ${displayUrl(url.href)}.` };
  }

  // Generic page-quality checks that work for any web, SPA or React Native Web project.
  private async checkPageHealth(description: string, url: URL): Promise<Check | null> {
    const where = displayUrl(url.href);
    if (/^page renders content$/i.test(description)) {
      let length = 0;
      try {
        await this.page.waitForFunction(() => (document.body?.innerText || '').trim().length > 0, null, { timeout: 8000 });
      } catch (error) {
        if (!(error instanceof errors.TimeoutError)) throw error;
      }
      length = await this.page.evaluate(() => (document.body?.innerText || '').trim().length);
      return { passed: length > 0, expected: 'The page renders visible content', observed: length > 0 ? `${where} rendered ${length} characters of visible text.` : `${where} rendered a blank page (no visible text).` };
    }
    if (/^no uncaught page errors$/i.test(description)) {
      const crashes = this.consoleLogs.filter(line => line.startsWith('[page-error]'));
      return { passed: crashes.length === 0, expected: 'No uncaught JavaScript errors on the page', observed: crashes.length === 0 ? `No uncaught JavaScript errors on ${where}.` : `Uncaught errors on ${where}: ${crashes.slice(0, 3).join(' | ')}` };
    }
    if (/^page has title$/i.test(description)) {
      const title = (await this.page.title()).trim();
      return { passed: title.length > 0, expected: 'The page sets a document title', observed: title ? `Title on ${url.pathname}: "${title}".` : `${where} has an empty <title>.` };
    }
    if (/^no horizontal scroll$/i.test(description)) {
      const dims = await this.page.evaluate(() => ({ scroll: document.documentElement.scrollWidth, view: window.innerWidth }));
      const passed = dims.scroll <= dims.view + 2;
      return { passed, expected: 'The layout fits the viewport width (no horizontal scrolling)', observed: `Content width ${dims.scroll}px vs viewport ${dims.view}px on ${where}.` };
    }
    if (/^images have alt text$/i.test(description)) {
      const missing = await this.page.evaluate(() => Array.from(document.images)
        .filter(img => img.offsetParent !== null && !img.hasAttribute('alt')).map(img => img.currentSrc || img.src).slice(0, 5));
      return { passed: missing.length === 0, expected: 'Every visible image has an alt attribute', observed: missing.length === 0 ? `All visible images on ${where} have alt text.` : `${missing.length} visible image(s) without alt text on ${where}.` };
    }
    if (/^no script injection dialog$/i.test(description)) {
      const injected = this.dialogs.filter(d => /autoqa-xss/i.test(d));
      return { passed: injected.length === 0, expected: 'Injected markup is not executed as script', observed: injected.length === 0 ? `No injected script ran on ${where}.` : `Injected script executed on ${where}: ${injected[0]}` };
    }
    const hidden = description.match(/^hidden text:\s*(.+)$/i);
    if (hidden) {
      const text = hidden[1].trim();
      let gone = true;
      try {
        await this.page.getByText(text, { exact: true }).first().waitFor({ state: 'hidden', timeout: 8000 });
      } catch (error) {
        if (!(error instanceof errors.TimeoutError)) throw error;
        gone = false;
      }
      return { passed: gone, expected: `"${text}" is no longer shown`, observed: `"${text}" was ${gone ? 'no longer visible' : 'still visible'} on ${where}.` };
    }
    return null;
  }

  // Finds the element a user would actually click: real buttons/links first, then exact visible text, then fuzzy matching.
  private async resolveClickable(target: string): Promise<Locator> {
    if (/^[#.\[]/.test(target) || /\b(button|btn|link|tab)\b/i.test(target)) return this.resolveLocator(target);
    const escaped = target.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    const exact = new RegExp(`^\\s*${escaped}\\s*$`, 'i');
    const candidates = [
      this.page.getByRole('button', { name: target, exact: true }),
      this.page.getByRole('link', { name: target, exact: true }),
      this.page.getByRole('tab', { name: target, exact: true }),
      this.page.locator('button, a, [role="button"], [role="link"], [role="tab"], [tabindex]:not([tabindex="-1"]), [onclick]').filter({ hasText: exact }),
      this.page.getByText(target, { exact: true }),
    ];
    for (const candidate of candidates) {
      const visibleMatch = candidate.and(this.page.locator(':visible'));
      if (await visibleMatch.count().catch(() => 0) > 0) return visibleMatch.last();
    }
    return this.resolveLocator(target);
  }

  private async visible(locator: Locator): Promise<boolean> {
    try {
      await locator.and(this.page.locator(':visible')).first().waitFor({ state: 'visible', timeout: 5000 });
      return true;
    } catch (error) {
      if (error instanceof errors.TimeoutError) return false;
      throw error;
    }
  }

  private async settlePage() {
    try {
      await this.page.waitForLoadState('load', { timeout: 2000 });
    } catch (error) {
      if (!(error instanceof errors.TimeoutError)) throw error;
    }
    try {
      await this.page.waitForLoadState('networkidle', { timeout: 600 });
    } catch (error) {
      if (!(error instanceof errors.TimeoutError)) throw error; // Dev servers can keep polling indefinitely.
    }
  }

  private assertAllowedUrl(url: URL, ...allowedBases: string[]): string {
    if (url.protocol !== 'http:' && url.protocol !== 'https:') {
      throw new Error('Navigation to external or disallowed origin is blocked by security policy.');
    }
    const allowedOrigins = allowedBases.map(b => new URL(b).origin);
    if (!allowedOrigins.includes(url.origin)) {
      throw new Error('Navigation to external or disallowed origin is blocked by security policy.');
    }
    return url.href;
  }

  private resolveUrl(target: string): string {
    if (/^[a-z][a-z0-9+.-]*:/i.test(target) || target.startsWith('//')) {
      const parsed = target.startsWith('//') ? new URL(`${new URL(this.baseUrl).protocol}${target}`) : new URL(target);
      return this.assertAllowedUrl(parsed, this.baseUrl, this.apiBaseUrl);
    }
    const base = this.baseUrl.replace(/\/+$/, '');
    if (target.startsWith('/')) return this.assertAllowedUrl(new URL(target, this.baseUrl), this.baseUrl, this.apiBaseUrl);
    const name = target.replace(/^the\s+/i, '').replace(/\s+page$/i, '').replace(/\s+/g, '').toLowerCase();
    return `${base}/${/^(home|homepage)$/.test(name) ? '' : name}`;
  }

  private resolveApiUrl(target: string): string {
    if (/^[a-z][a-z0-9+.-]*:/i.test(target) || target.startsWith('//')) {
      const parsed = target.startsWith('//') ? new URL(`${new URL(this.apiBaseUrl).protocol}${target}`) : new URL(target);
      return this.assertAllowedUrl(parsed, this.apiBaseUrl, this.baseUrl);
    }
    const normalizedPath = target.startsWith('/') ? target : `/${target}`;
    return this.assertAllowedUrl(new URL(normalizedPath, this.apiBaseUrl), this.apiBaseUrl, this.baseUrl);
  }

  private resolveLocator(target: string, fieldOnly = false): Locator {
    if (/^[#.\[]/.test(target)) return this.page.locator(target).first();
    const re = (s: string) => new RegExp(s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'), 'i');
    const role = target.match(/\b(button|btn|link|tab)\b/i);
    if (role) {
      const name = target.replace(role[0], '').trim();
      const kind = role[0].toLowerCase();
      const opts = name ? { name: re(name) } : {};
      if (kind === 'tab') {
        return this.page.getByRole('tab', opts).or(this.page.getByRole('button', opts)).or(this.page.getByRole('link', opts)).first();
      }
      return this.page.getByRole(kind === 'link' ? 'link' : 'button', opts).first();
    }
    const field = target.match(/(?:the\s+)?(\w+)\s+(?:field|input|text\s*box)/i)?.[1] || target;
    const attr = JSON.stringify(field);
    const fields = this.page.locator(`[id=${attr}], [name=${attr}], [data-testid=${attr}]`)
      .or(this.page.getByLabel(re(field))).or(this.page.getByPlaceholder(re(field)));
    if (fieldOnly) return fields.first();
    return fields.or(this.page.getByRole('button', { name: re(field) })).or(this.page.getByRole('link', { name: re(field) }))
      .or(this.page.getByText(re(field))).first();
  }

  private async record(stepIndex: number, action: RecordedAction, start: number, executionId: string,
    status: StepResult['status'], expected: string, observed: string, screenshotPath: string | null = null): Promise<StepResult> {
    const consoleLines = [...this.consoleLogs];
    const network = [...this.network];
    const failed = status === 'FAILED' || status === 'ERROR';
    if (failed) {
      if (this.api !== null) {
        screenshotPath = await this.captureDiagnostics(`${executionId}_step_${stepIndex}_diagnostics.png`, stepIndex, expected, observed, network, consoleLines);
      } else if (/^https?:\/\//i.test(this.page.url())) {
        screenshotPath = await this.capturePageScreenshot(`${executionId}_step_${stepIndex}_failure.png`);
      } else if (network.length || consoleLines.length) {
        screenshotPath = await this.captureDiagnostics(`${executionId}_step_${stepIndex}_diagnostics.png`, stepIndex, expected, observed, network, consoleLines);
      }
    }
    return {
      stepIndex, actionType: action.type, actionTarget: action.target || action.description || null,
      actionValue: action.value || null, status, expectedValue: expected, actualValue: observed,
      errorMessage: failed ? `Expected: ${expected}. ${observed}` : null, screenshotPath,
      consoleLogs: consoleLines.length ? JSON.stringify(consoleLines) : null,
      networkErrors: network.length ? JSON.stringify(network) : null, durationMs: Date.now() - start,
    };
  }

  private async capturePageScreenshot(name: string): Promise<string | null> {
    try {
      await this.page.evaluate(() => new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r)))).catch(() => {});
      await mkdir(this.screenshotDir, { recursive: true });
      await this.page.screenshot({
        path: path.join(this.screenshotDir, name),
        fullPage: false,
        timeout: 5000,
      });
      return name;
    } catch (error) {
      console.warn('Could not capture failure page screenshot:', describeError(error));
      return null;
    }
  }

  private async captureDiagnostics(name: string, step: number, expected: string, observed: string, network: string[], consoleLines: string[]): Promise<string | null> {
    let report: Page | undefined;
    try {
      report = await this.page.context().newPage();
      const section = (label: string, lines: string[]) => lines.length ? `<h2>${label}</h2><pre>${escapeHtml(lines.join('\n'))}</pre>` : '';
      await report.setContent(`<!doctype html><meta charset="utf-8"><meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'">
        <style>body{background:#0f172a;color:#e2e8f0;font:18px/1.5 system-ui;margin:32px}h2{font-size:18px;color:#93c5fd}pre,p{white-space:pre-wrap;overflow-wrap:anywhere}pre{background:#020617;padding:16px;font:16px/1.5 monospace}</style>
        <h1>Step ${step} &middot; Recorded diagnostics</h1><p><b>Expected:</b> ${escapeHtml(expected)}<br><b>Observed:</b> ${escapeHtml(observed)}</p>
        ${section('Network', network)}${section('Browser console', consoleLines)}`);
      await mkdir(this.screenshotDir, { recursive: true });
      await report.screenshot({ path: path.join(this.screenshotDir, name), fullPage: true, timeout: 5000 });
      return name;
    } catch (error) {
      console.warn('Could not capture diagnostics image; the recorded entries are still in the step report:', describeError(error));
      return null;
    } finally {
      if (report && !report.isClosed()) await report.close().catch(error => console.warn('Could not close diagnostics page:', describeError(error)));
    }
  }
}
