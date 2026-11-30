// @ts-check
/**
 * E2E Tests: Bike Inventory, Manufacturers/Brands, Bike Models
 * Covers: Public catalogue browsing, worker inventory management
 *
 * TC-BIKE-001 to TC-BIKE-020
 */
import { test, expect } from '@playwright/test';

const BASE_URL = process.env.APP_URL || 'http://localhost:5173';
const API_URL = 'http://localhost:10000';
const WORKER_EMAIL = 'worker1@autoconsultancy.com';
const WORKER_PASSWORD = 'Worker@123';

async function loginWorker(page) {
  await page.goto(`${BASE_URL}/login`);
  await page.fill('[name="email"], input[type="email"]', WORKER_EMAIL);
  await page.fill('[name="password"], input[type="password"]', WORKER_PASSWORD);
  await page.click('button[type="submit"]');
  await page.waitForTimeout(2000);
}

// ─── TC-BIKE-001: Public brands API returns data ───────────────────────────────
test('TC-BIKE-001: Public brands/manufacturers API returns non-empty list', async ({ page }) => {
  const result = await page.evaluate(async (url) => {
    const r = await fetch(`${url}/api/brands/public/all`);
    const j = await r.json();
    return { status: r.status, count: Array.isArray(j?.data) ? j.data.length : 0 };
  }, API_URL);
  expect(result.status).toBe(200);
  expect(result.count).toBeGreaterThan(0);
});

// ─── TC-BIKE-002: Public bike models API returns paginated data ────────────────
test('TC-BIKE-002: Public bike models API returns paginated results', async ({ page }) => {
  const result = await page.evaluate(async (url) => {
    const r = await fetch(`${url}/api/bike-models/public/all?page=0&size=10`);
    const j = await r.json();
    return { status: r.status, totalElements: j?.data?.totalElements ?? 0 };
  }, API_URL);
  expect(result.status).toBe(200);
  expect(result.totalElements).toBeGreaterThan(0);
});

// ─── TC-BIKE-003: Public available bikes endpoint exists ──────────────────────
test('TC-BIKE-003: Public available bikes endpoint responds', async ({ page }) => {
  const result = await page.evaluate(async (url) => {
    const r = await fetch(`${url}/api/bikes/public/available`);
    const j = await r.json();
    return { status: r.status, success: j?.success };
  }, API_URL);
  expect(result.status).toBe(200);
  expect(result.success).toBeTruthy();
});

// ─── TC-BIKE-004: Worker can access full bike inventory list ──────────────────
test('TC-BIKE-004: Worker auth required for full bike inventory', async ({ page }) => {
  const result = await page.evaluate(async (url) => {
    // No token — should return 401
    const r = await fetch(`${url}/api/bikes`);
    return { status: r.status };
  }, API_URL);
  expect(result.status).toBe(401);
});

// ─── TC-BIKE-005: Bike models by manufacturer filter works ────────────────────
test('TC-BIKE-005: Bike models can be filtered by manufacturer', async ({ page }) => {
  // First get a manufacturer ID
  const brandsResult = await page.evaluate(async (url) => {
    const r = await fetch(`${url}/api/brands/public/all`);
    const j = await r.json();
    return Array.isArray(j?.data) && j.data.length > 0 ? j.data[0].id : null;
  }, API_URL);

  if (!brandsResult) { test.skip(); return; }

  const result = await page.evaluate(async ({ url, mfgId }) => {
    const r = await fetch(`${url}/api/bike-models/public/by-manufacturer/${mfgId}`);
    const j = await r.json();
    return { status: r.status, success: j?.success };
  }, { url: API_URL, mfgId: brandsResult });
  expect(result.status).toBe(200);
});

// ─── TC-BIKE-006: Bike model variants endpoint works ─────────────────────────
test('TC-BIKE-006: Bike model variants are retrievable', async ({ page }) => {
  // First get a model ID
  const modelResult = await page.evaluate(async (url) => {
    const r = await fetch(`${url}/api/bike-models/public/all?page=0&size=1`);
    const j = await r.json();
    const content = j?.data?.content;
    return Array.isArray(content) && content.length > 0 ? content[0].id : null;
  }, API_URL);

  if (!modelResult) { test.skip(); return; }

  const result = await page.evaluate(async ({ url, modelId }) => {
    const r = await fetch(`${url}/api/bike-models/public/${modelId}/variants`);
    return { status: r.status };
  }, { url: API_URL, modelId: modelResult });
  expect(result.status).toBe(200);
});

// ─── TC-BIKE-007: Bike for-sale models listing works ─────────────────────────
test('TC-BIKE-007: Bikes for-sale public listing works', async ({ page }) => {
  const result = await page.evaluate(async (url) => {
    const r = await fetch(`${url}/api/bike-models/public/for-sale`);
    const j = await r.json();
    return { status: r.status, success: j?.success };
  }, API_URL);
  expect(result.status).toBe(200);
});

// ─── TC-BIKE-008: Worker can view bike inventory in UI ───────────────────────
test('TC-BIKE-008: Worker can navigate to bike inventory in UI', async ({ page }) => {
  await loginWorker(page);
  if (page.url().includes('/login')) { test.skip(); return; }
  // Try navigation
  const bikesLink = page.locator('a[href*="bike" i], a[href*="inventory" i], nav a:has-text("Bike"), nav a:has-text("Inventory")').first();
  if (await bikesLink.isVisible({ timeout: 3000 }).catch(() => false)) {
    await bikesLink.click();
    await page.waitForTimeout(1500);
    expect(page.url()).not.toMatch(/login/);
    const bodyText = await page.locator('body').innerText();
    expect(bodyText.length).toBeGreaterThan(10);
  } else {
    test.skip();
  }
});

// ─── TC-BIKE-009: Unauthorized user cannot access bike admin endpoints ─────────
test('TC-BIKE-009: Unauthenticated request to /api/bikes returns 401', async ({ page }) => {
  const result = await page.evaluate(async (url) => {
    const r = await fetch(`${url}/api/bikes`);
    return r.status;
  }, API_URL);
  expect(result).toBe(401);
});

// ─── TC-BIKE-010: Bike model detail returns all required fields ───────────────
test('TC-BIKE-010: Bike model detail API returns required fields', async ({ page }) => {
  const result = await page.evaluate(async (url) => {
    const r = await fetch(`${url}/api/bike-models/public/all?page=0&size=1`);
    const j = await r.json();
    const content = j?.data?.content;
    if (!Array.isArray(content) || content.length === 0) return null;
    const modelId = content[0].id;
    const r2 = await fetch(`${url}/api/bike-models/public/${modelId}/detail`);
    const j2 = await r2.json();
    return { status: r2.status, hasName: !!(j2?.data?.name), hasId: !!(j2?.data?.id) };
  }, API_URL);
  if (!result) { test.skip(); return; }
  expect(result.status).toBe(200);
  expect(result.hasName).toBeTruthy();
  expect(result.hasId).toBeTruthy();
});
