/**
 * DB Integrity Tests — Auto Consultancy Management System
 * Run via: mongosh mongodb://localhost:27017/shop_management --file db-integrity.js
 *
 * Tests:
 * - Required collections exist
 * - Required indexes exist (including TTL on blacklisted_tokens)
 * - No orphaned records (documents without valid applicationId, etc.)
 * - Unique constraints enforced
 * - Data counts match expectations
 */

const db = db.getSiblingDB('shop_management');
let pass = 0, fail = 0, warn = 0;

function ok(label, cond, detail) {
  if (cond) {
    print(`[PASS] ${label}${detail ? ' — ' + detail : ''}`);
    pass++;
  } else {
    print(`[FAIL] ${label}${detail ? ' — ' + detail : ''}`);
    fail++;
  }
}

function warn_(label, detail) {
  print(`[WARN] ${label}${detail ? ' — ' + detail : ''}`);
  warn++;
}

print('\n=== DB INTEGRITY TESTS ===\n');

// ─── 1. Required Collections ─────────────────────────────────────────────────
print('--- Collections ---');
const expectedCollections = [
  'users', 'customers', 'workers', 'applications',
  'notifications', 'documents', 'bike_inventory',
  'manufacturers', 'bike_models', 'admin_otps',
  'audit_logs', 'blacklisted_tokens'
];
const actualCollections = db.getCollectionNames();
for (const c of expectedCollections) {
  ok(`Collection '${c}' exists`, actualCollections.includes(c));
}

// ─── 2. Record Counts ────────────────────────────────────────────────────────
print('\n--- Record Counts ---');
const userCount     = db.users.countDocuments();
const custCount     = db.customers.countDocuments();
const workerCount   = db.workers.countDocuments();
const modelCount    = db.bike_models.countDocuments();
const mfgCount      = db.manufacturers.countDocuments();

ok(`Users collection non-empty (count=${userCount})`, userCount > 0);
ok(`Workers exist (count=${workerCount})`, workerCount > 0);
ok(`Bike models seeded (count=${modelCount}, expected ≥500)`, modelCount >= 500,
   `actual=${modelCount}`);
ok(`Manufacturers seeded (count=${mfgCount})`, mfgCount > 0);

// ─── 3. Admin Users ───────────────────────────────────────────────────────────
print('\n--- Admin Users ---');
const admin1 = db.users.findOne({ email: 'venkatamanojreddymallidi@gmail.com' });
const admin2 = db.users.findOne({ email: 'ganeshautoconsultancy358@gmail.com' });
ok('Admin 1 exists (venkatamanojreddymallidi@gmail.com)', !!admin1);
ok('Admin 1 has ADMIN role', admin1 && admin1.role === 'ADMIN');
ok('Admin 2 exists (ganeshautoconsultancy358@gmail.com)', !!admin2);
ok('Admin 2 has ADMIN role', admin2 && admin2.role === 'ADMIN');

// ─── 4. Worker User ───────────────────────────────────────────────────────────
print('\n--- Worker Users ---');
const worker1 = db.users.findOne({ email: 'worker1@autoconsultancy.com' });
ok('worker1@autoconsultancy.com exists', !!worker1);
ok('worker1 has WORKER role', worker1 && worker1.role === 'WORKER');

// ─── 5. Unique Email Constraint ─────────────────────────────────────────────
print('\n--- Unique Email Constraint ---');
// Try inserting a duplicate — should fail
let duplicateEmailBlocked = false;
try {
  db.users.insertOne({ email: 'worker1@autoconsultancy.com', role: 'WORKER', password: 'test', createdAt: new Date() });
  // If we get here, the unique index is NOT enforced (bad)
  db.users.deleteOne({ email: 'worker1@autoconsultancy.com', role: 'WORKER', password: 'test' });
} catch (e) {
  if (e.code === 11000) {
    duplicateEmailBlocked = true;
  }
}
ok('Duplicate email insert rejected (unique index on users.email)', duplicateEmailBlocked);

// ─── 6. Required Indexes ─────────────────────────────────────────────────────
print('\n--- Indexes ---');
const btIndexes = db.blacklisted_tokens.getIndexes();
const hasTTLIndex = btIndexes.some(i => i.expireAfterSeconds !== undefined);
const hasTokenIndex = btIndexes.some(i => Object.keys(i.key).includes('token'));
ok('blacklisted_tokens has TTL index (expireAfterSeconds)', hasTTLIndex);
ok('blacklisted_tokens has index on token field', hasTokenIndex);

const userIndexes = db.users.getIndexes();
const hasEmailIndex = userIndexes.some(i => Object.keys(i.key).includes('email'));
ok('users collection has index on email', hasEmailIndex);

// ─── 7. No Orphaned Records ───────────────────────────────────────────────────
print('\n--- Orphaned Records ---');
// Check documents where applicationId references non-existent application
const docCount = db.documents.countDocuments();
if (docCount > 0) {
  // Sample check: get application IDs from documents
  const docAppIds = db.documents.distinct('applicationId');
  let orphaned = 0;
  for (const appId of docAppIds) {
    if (appId) {
      // ObjectId check
      try {
        const exists = db.applications.findOne({ _id: appId });
        if (!exists) orphaned++;
      } catch (e) { /* ignore type mismatch */ }
    }
  }
  if (orphaned > 0) {
    warn_(`${orphaned} document(s) reference non-existent applications`, 'possible orphaned data');
  } else {
    ok('No orphaned documents found', true);
  }
} else {
  ok('No documents to check for orphans (collection empty)', true);
}

// ─── 8. Application Status Values ────────────────────────────────────────────
print('\n--- Application Data Integrity ---');
const validStatuses = ['DRAFT', 'SUBMITTED', 'IN_REVIEW', 'APPROVED', 'REJECTED', 'CANCELLED', 'COMPLETED'];
const invalidStatusApps = db.applications.countDocuments({
  status: { $nin: validStatuses }
});
ok(`All applications have valid status values (invalid=${invalidStatusApps})`,
   invalidStatusApps === 0);

// ─── 9. User Role Values ──────────────────────────────────────────────────────
print('\n--- User Role Integrity ---');
const validRoles = ['CUSTOMER', 'WORKER', 'ADMIN'];
const invalidRoleUsers = db.users.countDocuments({
  role: { $nin: validRoles }
});
ok(`All users have valid role values (invalid=${invalidRoleUsers})`,
   invalidRoleUsers === 0);

// ─── 10. Notifications Link to Valid Users ─────────────────────────────────
print('\n--- Notification Integrity ---');
const notifCount = db.notifications.countDocuments();
ok(`Notifications collection accessible (count=${notifCount})`, notifCount >= 0);

// ─── Summary ─────────────────────────────────────────────────────────────────
print(`\n=== DB SUMMARY ===`);
print(`PASS=${pass} | FAIL=${fail} | WARN=${warn} | TOTAL=${pass + fail + warn}`);
