import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import {
  GOLDEN_MESSAGE, REQUIRED_JOBS, TREE_ARTIFACT, TREE_FILE, WORKFLOW, isGoldenUpdate, latestRun, onlyGoldensChanged,
  parseTree, passedRequiredJobs, plan,
} from './golden_reuse.mjs';

const blob = (sha, mode = '100644') => `${mode} blob ${sha}`;
const tree = entries => parseTree(Object.entries(entries).map(([path, entry]) => `${entry}\t${path}`).join('\0') + '\0');
const tested = {
  'app/src/main/java/A.kt': blob('a1'),
  'app/src/test/screenshots/standard/gallery.png': blob('g1'),
  'app/src/test/screenshots/dark/old.png': blob('o1'),
  '.github/workflows/ci.yml': blob('c1'),
};

test('parseTree reads NUL-separated ls-tree records, paths with spaces included', () => {
  const entries = parseTree('100644 blob abc\tdir/a file.txt\x00100755 blob def\tscripts/x.sh\x00');
  assert.deepEqual([...entries], [['dir/a file.txt', '100644 blob abc'], ['scripts/x.sh', '100755 blob def']]);
});

test('changed, new and removed golden PNGs alone are golden-only', () => {
  const after = tree({
    ...tested,
    'app/src/test/screenshots/standard/gallery.png': blob('g2'),
    'app/src/test/screenshots/wide/new.png': blob('n1'),
  });
  after.delete('app/src/test/screenshots/dark/old.png');
  const check = onlyGoldensChanged(tree(tested), after);
  assert.equal(check.ok, true);
  assert.deepEqual(check.changed, [
    'app/src/test/screenshots/dark/old.png',
    'app/src/test/screenshots/standard/gallery.png',
    'app/src/test/screenshots/wide/new.png',
  ]);
});

test('an identical tree is golden-only', () => {
  assert.equal(onlyGoldensChanged(tree(tested), tree(tested)).ok, true);
});

test('any other changed file is not golden-only', () => {
  for (const [path, entry] of [
    ['app/src/main/java/A.kt', blob('a2')],
    ['.github/workflows/ci.yml', blob('c2')],
    ['app/src/test/screenshots/standard/notes.txt', blob('t1')],
    ['app/src/test/screenshots/gallery.png', blob('p1')],
    ['app/src/main/res/drawable/icon.png', blob('i1')],
    ['app/src/test/java/me/lvca/alba/app/screenshots/AppScreenshots.kt', blob('s1')],
  ]) {
    const check = onlyGoldensChanged(tree(tested), tree({ ...tested, [path]: entry }));
    assert.equal(check.ok, false, path);
    assert.match(check.reason, /not golden images/);
  }
});

test('a removed source file is not golden-only', () => {
  const after = tree(tested);
  after.delete('app/src/main/java/A.kt');
  assert.equal(onlyGoldensChanged(tree(tested), after).ok, false);
});

test('a golden that is a symlink, an executable or a submodule is not golden-only', () => {
  const path = 'app/src/test/screenshots/standard/gallery.png';
  for (const entry of [blob('g2', '120000'), blob('g2', '100755'), '160000 commit g2']) {
    assert.equal(onlyGoldensChanged(tree(tested), tree({ ...tested, [path]: entry })).ok, false, entry);
  }
});

test('only the bot golden commit with one parent is a golden update', () => {
  const head = { subject: GOLDEN_MESSAGE, author: 'alba-goldens-bot[bot]', parents: ['p'] };
  assert.equal(isGoldenUpdate(head), true);
  assert.equal(isGoldenUpdate({ ...head, author: 'Luca' }), false);
  assert.equal(isGoldenUpdate({ ...head, subject: 'test: update screenshot goldens again' }), false);
  assert.equal(isGoldenUpdate({ ...head, parents: ['p', 'q'] }), false);
});

test('a run passes only when every required job succeeded', () => {
  const jobs = REQUIRED_JOBS.map(name => ({ name, status: 'completed', conclusion: 'success' }));
  assert.equal(passedRequiredJobs([...jobs, { name: 'Screenshot tests', conclusion: 'failure' }]).ok, true);
  for (const conclusion of ['failure', 'cancelled', 'skipped', null]) {
    const verdict = passedRequiredJobs([{ ...jobs[0], conclusion }, ...jobs.slice(1)]);
    assert.equal(verdict.ok, false, String(conclusion));
  }
  assert.equal(passedRequiredJobs(jobs.slice(1)).ok, false);
});

test('the newest pull request run of the CI workflow is the one considered', () => {
  const run = (id, created, path = WORKFLOW, event = 'pull_request') => ({ id, created_at: created, path, event });
  assert.equal(latestRun([
    run(1, '2026-12-01T10:00:00Z'),
    run(2, '2026-12-01T11:00:00Z'),
    run(3, '2026-12-01T12:00:00Z', '.github/workflows/website.yml'),
    run(4, '2026-12-01T13:00:00Z', WORKFLOW, 'push'),
  ]).id, 2);
  assert.equal(latestRun([]), undefined);
});

const HEAD = { sha: 'b0b', subject: GOLDEN_MESSAGE, author: 'alba-goldens-bot[bot]', parents: ['x0x'] };
const passed = REQUIRED_JOBS.map(name => ({ name, status: 'completed', conclusion: 'success' }));
const goldenTree = () => tree({ ...tested, 'app/src/test/screenshots/standard/gallery.png': blob('g2') });

/** A fake of the GitHub API whose run of the parent finishes after `polls` polls. */
function io({ polls = 0, jobs = passed, testedTree = tree(tested), treeAfter = testedTree, prHead = HEAD.sha, ...rest } = {}) {
  let clock = 0;
  let remaining = polls;
  const calls = { sleeps: 0, trees: 0 };
  const run = () => ({
    id: 7, path: WORKFLOW, event: 'pull_request', created_at: '2026-12-01T10:00:00Z', html_url: 'https://ci/7',
    status: remaining > 0 ? 'in_progress' : 'completed',
  });
  return {
    calls,
    event: 'pull_request',
    expected: HEAD.sha,
    head: HEAD,
    tree: goldenTree(),
    findRuns: async sha => (sha === 'x0x' ? [run()] : []),
    getRun: async () => run(),
    getJobs: async () => jobs,
    getTestedTree: async () => (calls.trees++ === 0 ? testedTree : treeAfter),
    prHead: async () => prHead,
    sleep: async ms => { calls.sleeps++; clock += ms; remaining--; },
    now: () => clock,
    pollMs: 1000,
    waitMs: 10_000,
    ...rest,
  };
}

test('a golden update reuses the finished parent run that passed on the same files', async () => {
  const result = await plan(io());
  assert.equal(result.mode, 'reuse');
  assert.equal(result.run.html_url, 'https://ci/7');
});

test('a golden update waits for the parent run to finish before reusing it', async () => {
  const fake = io({ polls: 3 });
  assert.equal((await plan(fake)).mode, 'reuse');
  assert.equal(fake.calls.sleeps, 3);
});

test('the tree is read again after waiting when the run had not uploaded it yet', async () => {
  assert.equal((await plan(io({ polls: 1, testedTree: null, treeAfter: tree(tested) }))).mode, 'reuse');
  assert.equal((await plan(io({ polls: 1, testedTree: null, treeAfter: null }))).mode, 'full');
});

test('a parent run that is still running at the deadline means testing everything', async () => {
  const result = await plan(io({ polls: 100 }));
  assert.equal(result.mode, 'full');
  assert.match(result.reason, /did not finish in time/);
});

test('other changes since the tested tree mean testing everything, without waiting', async () => {
  const fake = io({ polls: 5, testedTree: tree({ ...tested, 'app/src/main/java/A.kt': blob('a0') }) });
  const result = await plan(fake);
  assert.equal(result.mode, 'full');
  assert.equal(fake.calls.sleeps, 0);
});

test('a parent run that did not pass means testing everything while this is the head', async () => {
  const failed = [{ ...passed[0], conclusion: 'failure' }, ...passed.slice(1)];
  assert.equal((await plan(io({ jobs: failed }))).mode, 'full');
  const result = await plan(io({ jobs: failed, prHead: 'newer' }));
  assert.equal(result.mode, 'superseded');
});

test('anything but a golden update by the bot, on a pull request, means testing everything', async () => {
  assert.equal((await plan(io({ event: 'push' }))).mode, 'full');
  assert.equal((await plan(io({ event: 'schedule', head: null }))).mode, 'full');
  assert.equal((await plan(io({ head: { ...HEAD, author: 'Luca' } }))).mode, 'full');
  assert.equal((await plan(io({ expected: 'other' }))).mode, 'full');
  assert.equal((await plan(io({ findRuns: async () => [] }))).mode, 'full');
});

test('the constants match the workflow and the golden commit', () => {
  const workflow = readFileSync(new URL('../.github/workflows/ci.yml', import.meta.url), 'utf8');
  assert.match(workflow, /^ {4}name: Build, JVM tests and lint$/m);
  assert.match(workflow, /"device":"pixel9Api36","suite":"all","title":"Android 36 device tests"/);
  assert.deepEqual(REQUIRED_JOBS, ['Build, JVM tests and lint', 'Android 36 device tests']);
  assert.match(workflow, new RegExp(`name: ${TREE_ARTIFACT}\\n`));
  assert.ok(workflow.includes(`/${TREE_FILE}`));
  const goldens = readFileSync(new URL('./ci_goldens.sh', import.meta.url), 'utf8');
  assert.ok(goldens.includes(`message='${GOLDEN_MESSAGE}'`));
});
