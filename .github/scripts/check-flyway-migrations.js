/**
 * Checks the Flyway migrations of a pull request against its target branch.
 *
 * Git merges two migrations with the same version without a conflict when
 * their file names differ, and the Control Plane then refuses to start. Flyway
 * also refuses a migration that is older than one already applied, or whose
 * content changed after it was applied.
 *
 * Usage: node check-flyway-migrations.js <target-ref> <head-ref>
 */
const { execFileSync } = require('node:child_process');

const MIGRATION_DIRECTORY = 'control-plane/src/main/resources/db/migration';
const VERSIONED_NAME = /^V([1-9][0-9]*)__\w+\.sql$/;

/**
 * Each argument maps a migration file name to its Git blob ID: at the tip of
 * the target branch, at the commit the pull request started from, and at the
 * head of the pull request. The starting commit separates what the pull request
 * changed from what the target branch gained since.
 *
 * @returns {string[]} one message per problem; empty when the change is safe
 */
function findProblems(target, start, head) {
  const problems = [];

  for (const [name, blob] of start) {
    if (name.startsWith('V') && head.get(name) !== blob) {
      problems.push(`${name} is already on the target branch and must not be changed, renamed, or deleted. Add a new migration instead.`);
    }
  }

  const highest = Math.max(0, ...[...target.keys()].map(versionOf).filter(Number.isInteger));
  const addedByVersion = new Map();
  for (const name of head.keys()) {
    // A file already on the target under the same name is a merge conflict or
    // the same change, not a second migration.
    if (start.has(name) || target.has(name) || name.startsWith('R__')) {
      continue;
    }
    const version = versionOf(name);
    if (version === null) {
      problems.push(`${name} must be named V<number>__<description>.sql, without leading zeros.`);
      continue;
    }
    if (version <= highest) {
      problems.push(`${name} must use a version above V${highest}, the highest on the target branch. Rebase and renumber it.`);
    }
    if (addedByVersion.has(version)) {
      problems.push(`${name} and ${addedByVersion.get(version)} use the same version.`);
    }
    addedByVersion.set(version, name);
  }
  return problems;
}

function versionOf(name) {
  const match = VERSIONED_NAME.exec(name);
  return match ? Number(match[1]) : null;
}

function readMigrations(commit) {
  const listing = execFileSync('git', ['ls-tree', '-z', `${commit}:${MIGRATION_DIRECTORY}`], { encoding: 'utf8' });
  return new Map(listing.split('\0').filter(Boolean).map((entry) => {
    const [metadata, name] = entry.split('\t');
    return [name, metadata.split(' ')[2]];
  }));
}

function main([targetRef, headRef]) {
  if (!targetRef || !headRef) {
    throw new Error('Usage: node check-flyway-migrations.js <target-ref> <head-ref>');
  }
  const start = execFileSync('git', ['merge-base', targetRef, headRef], { encoding: 'utf8' }).trim();
  const problems = findProblems(readMigrations(targetRef), readMigrations(start), readMigrations(headRef));
  for (const problem of problems) {
    console.error(problem);
  }
  if (problems.length > 0) {
    process.exitCode = 1;
  } else {
    console.log('Flyway migrations are safe to merge.');
  }
}

if (require.main === module) {
  main(process.argv.slice(2));
}

module.exports = { findProblems };
