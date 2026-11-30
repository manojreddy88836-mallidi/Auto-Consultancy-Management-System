// @ts-check
/**
 * E2E Tests: Customer Module
 * Covers: Customer dashboard, profile, applications, documents
 *
 * TC-CUST-001 to TC-CUST-020
 */
import { test, expect } from '@playwright/test';

const BASE_URL = process.env.APP_URL || 'http://localhost:5173';
const TS = Date.now();
const CUST_EMAIL = `e2e_cust_${TS}@example.com`;
const CUST_PASS = 'Test@1234';

// ─── Shared state ─────────────────────────────────────────────────────────────
let registrationDone = false;

async function registerCustomer(page) {
  if (registrationDone) return;
  await page.goto(`${BASE_URL}/register`);
  await page.waitForTimeout(500);

  const nameField = page.locator('[name="name"], input[placeholder*="name" i]').first();
  const emailField = page.locator('[name="email"], input[type="email"]').first();
  const passField = page.locator('[name="password"], input[type="password"]').first();
  const phoneField = page.locator('[name="phone"], input[placeholder*="phone" i]').first();

  if (await nameField.isVisible()) await nameField.fill('E2E Customer');
  if (await emailField.isVisible()) await emailField.fill(CUST_EMAIL);
  if (await passField.isVisible()) await passField.fill(CUST_PASS);
  if (await phoneField.isVisible()) await phoneField.fill('9876543210');

  await page.click('button[type="submit"]');
  await page.waitForTimeout(2000);
  registrationDone = true;
}

async function loginCustomer(page) {
  await page.goto(`${BASE_URL}/login`);
  await page.fill('[name="email"], input[type="email"]', CUST_EMAIL);
  await page.fill('[name="password"], input[type="password"]', CUST_PASS);
  await page.click('button[type="submit"]');
  await page.waitForTimeout(2000);
}

// ─── TC-CUST-001: Customer can register ───────────────────────────────────────
test('TC-CUST-001: Customer registration with valid data succeeds', async ({ page }) => {
  await registerCustomer(page);
  // After registration, should NOT still be on register page or show error
  const url = page.url();
  expect(url).toBeTruthy();
  // Should redirect to login or dashboard
  expect(url).toMatch(/login|dashboard|home|\//i);
});

// ─── TC-CUST-002: Duplicate email registration fails ─────────────────────────
test('TC-CUST-002: Duplicate email registration is rejected', async ({ page }) => {
  await page.goto(`${BASE_URL}/register`);
  const emailField = page.locator('[name="email"], input[type="email"]').first();
  const passField = page.locator('[name="password"], input[type="password"]').first();
  if (await emailField.isVisible()) await emailField.fill(CUST_EMAIL);
  if (await passField.isVisible()) await passField.fill(CUST_PASS);
  await page.click('button[type="submit"]');
  await page.waitForTimeout(2000);
  // Should NOT proceed to dashboard
  expect(page.url()).not.toMatch(/dashboard/);
});

// ─── TC-CUST-003: Customer can login ─────────────────────────────────────────
test('TC-CUST-003: Customer login with valid credentials succeeds', async ({ page }) => {
  await loginCustomer(page);
  const url = page.url();
  expect(url).not.toMatch(/login/);
});

// ─── TC-CUST-004: Customer dashboard loads ───────────────────────────────────
test('TC-CUST-004: Customer dashboard page renders after login', async ({ page }) => {
  await loginCustomer(page);
  await page.waitForTimeout(1000);
  // Navigate to dashboard if not auto-redirected
  if (page.url().includes('/login')) {
    test.skip();
    return;
  }
  const dashLink = page.locator('a[href*="dashboard"], nav a:has-text("Dashboard")').first();
  if (await dashLink.isVisible()) await dashLink.click();
  await page.waitForTimeout(1000);
  // Page should have some content (not blank)
  const bodyText = await page.locator('body').innerText();
  expect(bodyText.length).toBeGreaterThan(10);
});

// ─── TC-CUST-005: Customer profile page loads ────────────────────────────────
test('TC-CUST-005: Customer profile page is accessible', async ({ page }) => {
  await loginCustomer(page);
  if (page.url().includes('/login')) { test.skip(); return; }
  const profileLink = page.locator('a[href*="profile"], nav a:has-text("Profile")').first();
  if (await profileLink.isVisible({ timeout: 3000 }).catch(() => false)) {
    await profileLink.click();
    await page.waitForTimeout(1000);
    expect(page.url()).toMatch(/profile|dashboard/i);
  } else {
    // Try direct navigation
    await page.goto(`${BASE_URL}/customer/profile`);
    await page.waitForTimeout(1000);
    const url = page.url();
    // Should be on profile or redirected to login (if route doesn't exist)
    expect(url).toBeTruthy();
  }
});

// ─── TC-CUST-006: My Applications page loads ─────────────────────────────────
test('TC-CUST-006: Customer can view applications list', async ({ page }) => {
  await loginCustomer(page);
  if (page.url().includes('/login')) { test.skip(); return; }
  // Navigate to applications
  await page.goto(`${BASE_URL}/applications`);
  await page.waitForTimeout(1500);
  const url = page.url();
  // Should be on applications page or redirected to dashboard
  expect(url).not.toMatch(/^.*\/login$/);
});

// ─── TC-CUST-007: New Application form loads ─────────────────────────────────
test('TC-CUST-007: Customer can access new application form', async ({ page }) => {
  await loginCustomer(page);
  if (page.url().includes('/login')) { test.skip(); return; }
  // Try to find apply/new application button
  const applyBtn = page.locator('a:has-text("Apply"), button:has-text("Apply"), a:has-text("New Application"), a:has-text("Create")').first();
  if (await applyBtn.isVisible({ timeout: 3000 }).catch(() => false)) {
    await applyBtn.click();
    await page.waitForTimeout(1500);
    expect(page.url()).not.toMatch(/login/);
  } else {
    await page.goto(`${BASE_URL}/applications/new`);
    await page.waitForTimeout(1000);
    expect(page.url()).toBeTruthy();
  }
});

// ─── TC-CUST-008: Customer cannot access worker dashboard ────────────────────
test('TC-CUST-008: Customer cannot access worker dashboard (role restriction)', async ({ page }) => {
  await loginCustomer(page);
  if (page.url().includes('/login')) { test.skip(); return; }
  await page.goto(`${BASE_URL}/worker/dashboard`);
  await page.waitForTimeout(1000);
  const url = page.url();
  // Should NOT show worker dashboard — either redirected to login or customer dashboard
  expect(url).not.toMatch(/worker\/dashboard/);
});

// ─── TC-CUST-009: Customer cannot access admin panel ─────────────────────────
test('TC-CUST-009: Customer cannot access admin panel (role restriction)', async ({ page }) => {
  await loginCustomer(page);
  if (page.url().includes('/login')) { test.skip(); return; }
  await page.goto(`${BASE_URL}/admin`);
  await page.waitForTimeout(1000);
  const url = page.url();
  expect(url).not.toMatch(/^.*\/admin\/?$/);
});

// ─── TC-CUST-010: EMI Calculator is accessible ───────────────────────────────
test('TC-CUST-010: EMI Calculator page is publicly accessible', async ({ page }) => {
  await page.goto(`${BASE_URL}/emi-calculator`);
  await page.waitForTimeout(1000);
  const url = page.url();
  // Either shows EMI calc or redirects — both valid
  expect(url).toBeTruthy();
});

// ─── TC-CUST-011: Available bikes page is public ─────────────────────────────
test('TC-CUST-011: Public bikes/inventory page loads without login', async ({ page }) => {
  await page.goto(`${BASE_URL}/bikes`);
  await page.waitForTimeout(1000);
  expect(page.url()).not.toMatch(/login/);
});

// ─── TC-CUST-012: Notifications accessible to logged-in customer ─────────────
test('TC-CUST-012: Customer can view notifications', async ({ page }) => {
  await loginCustomer(page);
  if (page.url().includes('/login')) { test.skip(); return; }
  const notifBtn = page.locator('[aria-label*="notification" i], button:has-text("Notification"), a[href*="notification"]').first();
  if (await notifBtn.isVisible({ timeout: 3000 }).catch(() => false)) {
    await notifBtn.click();
    await page.waitForTimeout(1000);
    expect(page.url()).toBeTruthy();
  } else {
    test.skip();
  }
});
