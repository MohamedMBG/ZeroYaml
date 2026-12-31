const assert = require('node:assert/strict');
const { test } = require('node:test');

const { findProblems } = require('./check-flyway-migrations.js');

const start = new Map([['V1__a.sql', 'blob1'], ['V2__b.sql', 'blob2']]);
const withFiles = (base, ...names) => new Map([...base, ...names.map((name) => [name, `blob-${name}`])]);

function assertOneProblem(problems, pattern) {
  assert.equal(problems.length, 1, problems.join('\n'));
  assert.match(problems[0], pattern);
}

test('accepts a change without migrations, even when the target moved on', () => {
  assert.deepEqual(findProblems(withFiles(start, 'V3__c.sql'), start, start), []);
});

test('accepts new versions above the target, compared as numbers', () => {
  const nine = withFiles(start, 'V9__i.sql');
  assert.deepEqual(findProblems(nine, nine, withFiles(nine, 'V10__j.sql', 'V11__k.sql')), []);
});

test('rejects a version the target gained after the branch started', () => {
  assertOneProblem(findProblems(withFiles(start, 'V3__c.sql'), start, withFiles(start, 'V3__other.sql')), /above V3/);
});

test('rejects a version below the highest on the target', () => {
  assertOneProblem(findProblems(withFiles(start, 'V4__d.sql'), start, withFiles(start, 'V3__c.sql')), /above V4/);
});

test('rejects two added migrations with one version', () => {
  assertOneProblem(findProblems(start, start, withFiles(start, 'V3__c.sql', 'V3__d.sql')), /same version/);
});

test('rejects an edited or deleted migration', () => {
  assertOneProblem(findProblems(start, start, new Map([...start, ['V2__b.sql', 'edited']])), /V2__b\.sql .* must not be changed/);
  assertOneProblem(findProblems(start, start, new Map([['V1__a.sql', 'blob1']])), /V2__b\.sql .* must not be changed/);
});

test('rejects names outside the convention', () => {
  for (const name of ['V03__c.sql', 'V3_c.sql', 'v3__c.sql', 'V3.1__c.sql']) {
    assertOneProblem(findProblems(start, start, withFiles(start, name)), /must be named/);
  }
});

test('leaves repeatable migrations free to change', () => {
  const repeatable = withFiles(start, 'R__view.sql');
  assert.deepEqual(findProblems(repeatable, repeatable, new Map([...start, ['R__view.sql', 'edited']])), []);
});
