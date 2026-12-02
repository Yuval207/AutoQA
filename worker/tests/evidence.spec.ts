import { test, expect } from '@playwright/test';
import { createServer } from 'node:http';
import { readFile, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { ActionExecutor } from '../src/actions/executor';
import { executeScenario } from '../src/actions/scenario';
import type { TestAction, TestCase } from '../src/types';

function plan(actions: TestAction[], ...checks: string[]): TestCase {
  return {
    executionId: 'case', scenarioId: 'scenario', scenarioName: 'Browse books', featureName: 'Catalog',
    actions: JSON.stringify(actions), expectedOutcomes: JSON.stringify(checks.map(description => ({ description }))), preconditions: null
  };
}

test('a missing API route fails its HTTP check with the actual exchange, not the current browser screen', async ({ page, context }, info) => {
  const server = createServer((req, res) => {
    if (req.url === '/shell') { res.writeHead(200, { 'Content-Type': 'text/html' }); res.end('<h1>Home</h1>'); }
    else if (req.url === '/books') { res.writeHead(200, { 'Content-Type': 'application/json' }); res.end('[]'); }
    else { res.writeHead(404); res.end('private response body'); }
  });
  await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve));
  try {
    const address = server.address();
    if (!address || typeof address === 'string') throw new Error('No local fixture port');
    const base = `http://127.0.0.1:${address.port}`;
    const executor = new ActionExecutor(page, base, info.outputDir, 'run');
    await page.setContent('<h1>Unrelated screen</h1>');
    const capturedText = context.waitForEvent('page').then(async report => {
      await report.getByRole('heading', { name: 'Network', exact: true }).waitFor();
      return report.locator('body').innerText();
    });
    const [{ result, finding }, text] = await Promise.all([
      executeScenario(executor, plan([{ type: 'API_REQUEST', target: '/api/books?token=hidden' }], 'HTTP 2xx')), capturedText,
    ]);
    const failed = result.steps[1];
    expect(result.status).toBe('FAILED');
    expect(failed.expectedValue).toContain('HTTP 200-299');
    expect(failed.actualValue).toContain(`GET ${base}/api/books returned HTTP 404 Not Found`);
    expect(text).toContain(failed.actualValue!);
    expect(text).not.toMatch(/Unrelated screen|token=hidden|private response body/);
    expect(finding?.category).toBe('API_ERROR');
    expect(finding?.evidenceRefs).toBe('case_step_2_diagnostics.png');
    expect((await readFile(join(info.outputDir, 'run', finding!.evidenceRefs!))).subarray(1, 4).toString()).toBe('PNG');
    await expect(page.getByRole('heading')).toHaveText('Unrelated screen');

    const negative = await executeScenario(executor, plan([{ type: 'API_REQUEST', target: '/missing' }], 'status = 404'));
    expect(negative.result.status).toBe('PASSED');
    expect(negative.result.actualResult).toContain('HTTP 404 Not Found');
    expect(negative.result.steps.every(s => s.screenshotPath === null)).toBe(true);

    const shell = await executeScenario(executor, plan([{ type: 'API_REQUEST', target: '/shell' }], 'HTTP 2xx', 'JSON response'));
    expect(shell.result.status).toBe('FAILED');
    expect(shell.result.actualResult).toContain('HTTP 200 OK (text/html). The response was not served as JSON.');
    const books = await executeScenario(executor, plan([{ type: 'API_REQUEST', target: '/books' }], 'HTTP 2xx', 'JSON response'));
    expect(books.result.status).toBe('PASSED');
    expect(books.result.actualResult).toContain('valid JSON');
  } finally {
    await new Promise<void>((resolve, reject) => server.close(err => err ? reject(err) : resolve()));
  }
});

test('only the triggering step contributes console and failed requests to the finding', async ({ page }, info) => {
  const base = 'http://fixture.test';
  await page.route(`${base}/catalog`, route => route.fulfill({
    contentType: 'text/html', body: `
    <script>console.warn("earlier navigation")</script>
    <button onclick="console.error('stock lookup failed');fetch('/stock?key=private').catch(()=>{})">Check stock</button>
    <script>const textOnlyInSource = 'Available today';</script>` }));
  await page.route(`${base}/stock**`, route => route.abort('connectionrefused'));
  const { result, finding } = await executeScenario(new ActionExecutor(page, base, info.outputDir, 'run'),
    plan([{ type: 'NAVIGATE', target: '/catalog' }, { type: 'CLICK', target: 'Check stock button' }], 'Available today'));
  expect(result.status).toBe('FAILED');
  expect(result.actualResult).toContain('"Available today" was not visible');
  expect(finding?.consoleErrors).toContain('stock lookup failed');
  expect(finding?.consoleErrors).not.toContain('earlier navigation');
  expect(finding?.networkErrors).toContain('GET http://fixture.test/stock - no response');
  expect(finding?.networkErrors).not.toContain('key=private');
  expect(finding?.evidenceRefs).toBe('case_step_3_failure.png');
  expect(finding?.evidenceRefs).toBe(result.steps[2].screenshotPath);
  expect((await readFile(join(info.outputDir, 'run', finding!.evidenceRefs!))).subarray(1, 4).toString()).toBe('PNG');
});

test('a visible error on the project frontend is scrolled into view and captured directly instead of a diagnostics card', async ({ page }, info) => {
  const base = 'http://fixture.test';
  await page.route(`${base}/checkout`, route => route.fulfill({
    contentType: 'text/html', body: `
    <div style="height: 1100px">Top section</div>
    <button onclick="console.error('Coupon overflow');const el=document.getElementById('err');el.style.display='block';el.innerText='Error: Coupon engine failed: discount overflow';">Apply</button>
    <div id="err" class="alert alert-danger" style="display:none"></div>` }));
  const { result, finding } = await executeScenario(new ActionExecutor(page, base, info.outputDir, 'run'),
    plan([{ type: 'NAVIGATE', target: '/checkout' }, { type: 'CLICK', target: 'Apply button' }], '50% discount applied'));
  expect(result.status).toBe('FAILED');
  expect(finding?.evidenceRefs).toBe('case_step_3_failure.png');
  expect(finding?.consoleErrors).toContain('Coupon overflow');
  expect((await readFile(join(info.outputDir, 'run', finding!.evidenceRefs!))).subarray(1, 4).toString()).toBe('PNG');
  const box = await page.locator('#err').boundingBox();
  expect(box).not.toBeNull();
  expect(box!.y).toBeGreaterThanOrEqual(0);
  expect(box!.y + box!.height).toBeLessThanOrEqual(720);
});

test('a UI failure without console or network errors still captures the project frontend screenshot', async ({ page }, info) => {
  const base = 'http://fixture.test';
  await page.route(`${base}/login`, route => route.fulfill({
    contentType: 'text/html', body: `
    <button onclick="document.getElementById('msg').innerText='Invalid credentials'">Log in</button>
    <div id="msg" role="alert"></div>` }));
  const { result, finding } = await executeScenario(new ActionExecutor(page, base, info.outputDir, 'run'),
    plan([{ type: 'NAVIGATE', target: '/login' }, { type: 'CLICK', target: 'Log in button' }], 'Welcome back'));
  expect(result.status).toBe('FAILED');
  expect(finding?.consoleErrors).toBeNull();
  expect(finding?.networkErrors).toBeNull();
  expect(finding?.evidenceRefs).toBe('case_step_3_failure.png');
  expect((await readFile(join(info.outputDir, 'run', finding!.evidenceRefs!))).subarray(1, 4).toString()).toBe('PNG');
});

test('a passed page check records the actual heading and case-sensitive path without screenshots', async ({ page }, info) => {
  const base = 'http://fixture.test';
  await page.route(`${base}/BrowseBooks`, route => route.fulfill({ contentType: 'text/html', body: '<h1>New arrivals</h1>' }));
  const { result, finding } = await executeScenario(new ActionExecutor(page, base, info.outputDir, 'run'),
    plan([{ type: 'NAVIGATE', target: '/BrowseBooks' }], 'page path: /BrowseBooks', 'visible heading: New arrivals'));
  expect(result.status).toBe('PASSED');
  expect(result.actualResult).toContain('heading "New arrivals" was visible on http://fixture.test/BrowseBooks');
  expect(finding).toBeNull();
  expect(result.steps.every(s => s.screenshotPath === null)).toBe(true);
});

test('no recorded diagnostic means no invented file; manual or invalid scenarios are not passes', async ({ page }, info) => {
  const executor = new ActionExecutor(page, 'http://fixture.test', info.outputDir, 'run');
  await page.setContent('<nav>Books</nav><h1 hidden>Books</h1>');
  const missing = await executeScenario(executor, plan([], 'visible heading: Books'));
  expect(missing.result.status).toBe('FAILED');
  expect(missing.finding?.evidenceRefs).toBeNull();
  expect(missing.result.steps[0].screenshotPath).toBeNull();
  expect((await executeScenario(executor, plan([{ type: 'CUSTOM', description: 'Check the printed receipt' }]))).result.status).toBe('SKIPPED');
  expect((await executeScenario(executor, { ...plan([]), actions: 'invalid' })).result.status).toBe('ERROR');
});

test('a failed image write keeps the HTTP evidence without publishing a broken link', async ({ page }, info) => {
  const file = info.outputPath('not-a-directory');
  await writeFile(file, 'fixture');
  await page.route('http://fixture.test/catalog', route => route.fulfill({ status: 503, body: 'Unavailable' }));
  const { result, finding } = await executeScenario(new ActionExecutor(page, 'http://fixture.test', file, 'run'),
    plan([{ type: 'NAVIGATE', target: '/catalog' }]));
  expect(result.status).toBe('FAILED');
  expect(finding?.networkErrors).toContain('HTTP 503 Service Unavailable');
  expect(finding?.evidenceRefs).toBeNull();
  expect(result.steps[0].screenshotPath).toBeNull();
});
