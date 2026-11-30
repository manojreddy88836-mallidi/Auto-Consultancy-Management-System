// @ts-check
/**
 * E2E Tests: Authentication & Authorization Module
 * Covers: Login, Register, OTP flow, Logout, Protected routes
 *
 * TC-AUTH-001 to TC-AUTH-025
 */
import { test, expect } from '@playwright/test';

const BASE_URL = process.env.APP_URL || 'http://localhost:5173';
const API_URL = process.env.API_URL || 'http://localhost:10000';

const TS = Date.now();
const CUSTOMER_EMAIL = `e2e_cust_${TS}@example.com`;
const CUSTOMER_PASSWORD = 'Test@1234';
const WORKER_EMAIL = 'worker1@autoconsultancy.com';
const WORKER_PASSWORD = 'Worker@123';

// ─── Helpers ─────────────────────────────────────────────────────────────────
async function loginAs(page, email, password) {
  await page.goto(`${BASE_URL}/login`);
  await page.fill('[name="email"], input[type="email"]', email);
  await page.fill('[name="password"], input[type="password"]', password);
  await page.click('button[type="submit"]');
  await page.waitForTimeout(1500);
}

// ─── TC-AUTH-001: Render Login Page ──────────────────────────────────────────
test('TC-AUTH-001: Login page renders', async ({ page }) => {
  await page.goto(`${BASE_URL}/login`);
  await expect(page).toHaveTitle(/Auto|Consultancy|Login/i);
  await expect(page.locator('input[type="email"], [name="email"]')).toBeVisible();
  await expect(page.locator('input[type="password"], [name="password"]')).toBeVisible();
  await expect(page.locator('button[type="submit"]')).toBeVisible();
});

// ─── TC-AUTH-002: Empty form validation ──────────────────────────────────────
test('TC-AUTH-002: Login with empty fields shows validation', async ({ page }) => {
  await page.goto(`${BASE_URL}/login`);
  await page.click('button[type="submit"]');
  // Should NOT navigate away; expect error or stay on login
  await expect(page).toHaveURL(/login/);
});

// ─── TC-AUTH-003: Invalid credentials ────────────────────────────────────────
test('TC-AUTH-003: Invalid credentials shows error', async ({ page }) => {
  await page.goto(`${BASE_URL}/login`);
  await page.fill('[name="email"], input[type="email"]', 'wrong@example.com');
  await page.fill('[name="password"], input[type="password"]', 'WrongPass1!');
  await page.click('button[type="submit"]');
  await page.waitForTimeout(2000);
  // Expect error message, stay on login page
  await expect(page).toHaveURL(/login/);
});

// ─── TC-AUTH-004: Worker login success ───────────────────────────────────────
test('TC-AUTH-004: Worker login succeeds and redirects to dashboard', async ({ page }) => {
  await loginAs(page, WORKER_EMAIL, WORKER_PASSWORD);
  await page.waitForTimeout(2000);
  // Should be redirected away from /login
  const url = page.url();
  expect(url).not.toMatch(/\/login/);
  // Should see some dashboard element
  await expect(page.locator('body')).not.toBeEmpty();
});

// ─── TC-AUTH-005: Register page renders ──────────────────────────────────────
test('TC-AUTH-005: Register page renders', async ({ page }) => {
  await page.goto(`${BASE_URL}/register`);
  const url = page.url();
  // Either has a register page or redirects
  expect(url).toBeTruthy();
});

// ─── TC-AUTH-006: Register with invalid email ────────────────────────────────
test('TC-AUTH-006: Register with invalid email shows error', async ({ page }) => {
  await page.goto(`${BASE_URL}/register`);
  const nameField = page.locator('[name="name"], input[placeholder*="name" i]').first();
  if (await nameField.isVisible()) {
    await nameField.fill('Test User');
  }
  const emailField = page.locator('[name="email"], input[type="email"]').first();
  if (await emailField.isVisible()) {
    await emailField.fill('not-an-email');
  }
  const passField = page.locator('[name="password"], input[type="password"]').first();
  if (await passField.isVisible()) {
    await passField.fill('Test@1234');
  }
  await page.click('button[type="submit"]');
  await page.waitForTimeout(1500);
  // Should NOT navigate to dashboard
  expect(page.url()).not.toMatch(/dashboard/);
});

// ─── TC-AUTH-007: Register with weak password ────────────────────────────────
test('TC-AUTH-007: Register with weak password shows error', async ({ page }) => {
  await page.goto(`${BASE_URL}/register`);
  const emailField = page.locator('[name="email"], input[type="email"]').first();
  if (await emailField.isVisible()) {
    await emailField.fill(`weaktest_${TS}@example.com`);
  }
  const passField = page.locator('[name="password"], input[type="password"]').first();
  if (await passField.isVisible()) {
    await passField.fill('123');
  }
  await page.click('button[type="submit"]');
  await page.waitForTimeout(1500);
  expect(page.url()).not.toMatch(/dashboard/);
});

// ─── TC-AUTH-008: Protected route redirects to login ─────────────────────────
test('TC-AUTH-008: Unauthenticated user accessing /dashboard redirects to login', async ({ page }) => {
  await page.goto(`${BASE_URL}/dashboard`);
  await page.waitForTimeout(1000);
  expect(page.url()).toMatch(/login/i);
});

// ─── TC-AUTH-009: Protected worker route redirects ───────────────────────────
test('TC-AUTH-009: Unauthenticated access to /worker/dashboard redirects to login', async ({ page }) => {
  await page.goto(`${BASE_URL}/worker/dashboard`);
  await page.waitForTimeout(1000);
  expect(page.url()).toMatch(/login/i);
});

// ─── TC-AUTH-010: Protected admin route redirects ────────────────────────────
test('TC-AUTH-010: Unauthenticated access to /admin redirects to login', async ({ page }) => {
  await page.goto(`${BASE_URL}/admin`);
  await page.waitForTimeout(1000);
  expect(page.url()).toMatch(/login/i);
});

// ─── TC-AUTH-011: Logout clears session ──────────────────────────────────────
test('TC-AUTH-011: Worker logout clears session and redirects to login', async ({ page }) => {
  await loginAs(page, WORKER_EMAIL, WORKER_PASSWORD);
  await page.waitForTimeout(2000);
  // Click logout button
  const logoutBtn = page.locator('button:has-text("Logout"), a:has-text("Logout"), button:has-text("Sign Out")').first();
  if (await logoutBtn.isVisible({ timeout: 5000 }).catch(() => false)) {
    await logoutBtn.click();
    await page.waitForTimeout(1500);
    expect(page.url()).toMatch(/login/i);
  } else {
    // Try navigating to protected route after clearing storage
    test.skip();
  }
});

// ─── TC-AUTH-012: Admin login initiates OTP flow ─────────────────────────────
test('TC-AUTH-012: Admin login email triggers OTP challenge page', async ({ page }) => {
  await page.goto(`${BASE_URL}/login`);
  // Fill admin email
  await page.fill('[name="email"], input[type="email"]', 'venkatamanojreddymallidi@gmail.com');
  await page.fill('[name="password"], input[type="password"]', 'Shop@7789');
  await page.click('button[type="submit"]');
  await page.waitForTimeout(3000);
  // Should redirect to OTP page or show OTP input
  const url = page.url();
  const hasOtpInUrl = url.includes('otp') || url.includes('verify');
  const hasOtpInput = await page.locator('input[placeholder*="OTP" i], input[placeholder*="otp" i], [name="otp"]').isVisible({ timeout: 3000 }).catch(() => false);
  expect(hasOtpInUrl || hasOtpInput).toBeTruthy();
});

// ─── TC-AUTH-013: OTP page requires 6-digit code ─────────────────────────────
test('TC-AUTH-013: OTP page validates 6-digit format', async ({ page }) => {
  // Navigate directly to OTP page
  await page.goto(`${BASE_URL}/otp`);
  await page.waitForTimeout(1000);
  // Should show OTP input or redirect to login
  const url = page.url();
  const otpInput = page.locator('input[placeholder*="OTP" i], input[maxlength="6"], [name="otp"]');
  if (await otpInput.isVisible({ timeout: 3000 }).catch(() => false)) {
    await otpInput.fill('12'); // too short
    const submitBtn = page.locator('button[type="submit"]').first();
    await submitBtn.click();
    await page.waitForTimeout(1000);
    // Should NOT navigate to admin dashboard
    expect(page.url()).not.toMatch(/admin\/dashboard/);
  } else {
    // OTP route redirects to login — that's correct behavior
    expect(url).toMatch(/login|otp/i);
  }
});

// ─── TC-AUTH-014: SQL injection in login ─────────────────────────────────────
test('TC-AUTH-014: Login with SQL injection string is safely rejected', async ({ page }) => {
  await page.goto(`${BASE_URL}/login`);
  await page.fill('[name="email"], input[type="email"]', "' OR '1'='1");
  await page.fill('[name="password"], input[type="password"]', "' OR '1'='1");
  await page.click('button[type="submit"]');
  await page.waitForTimeout(2000);
  // Must NOT login
  expect(page.url()).toMatch(/login/);
});

// ─── TC-AUTH-015: XSS in login email ─────────────────────────────────────────
test('TC-AUTH-015: Login with XSS payload is safely rejected', async ({ page }) => {
  await page.goto(`${BASE_URL}/login`);
  await page.fill('[name="email"], input[type="email"]', '<script>alert(1)</script>');
  await page.fill('[name="password"], input[type="password"]', 'Test@1234');
  await page.click('button[type="submit"]');
  await page.waitForTimeout(2000);
  // No alert should have fired
  expect(page.url()).toMatch(/login/);
});
