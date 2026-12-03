#!/usr/bin/env node
// Lets a pull request run whose head is the bot's golden update reuse the results of the run that fully tested the
// commit before it, instead of building and testing everything again (.github/workflows/ci.yml "Plan the checks",
// AGENTS.md "Screenshot goldens").
//
//   golden_reuse.mjs plan
//     Run from the pull request's merge checkout with the history back to the head's parent (fetch depth 3): HEAD^2 is
//     the pull request head. Environment: EVENT_NAME, HEAD_SHA (the pull request head), PR_NUMBER, REPO and GH_TOKEN
//     (actions and pull requests: read). Appends `mode=full|reuse|superseded` and, for reuse, `reused-run=<url>` to
//     $GITHUB_OUTPUT and prints the reason.
//
// Reuse is safe because it compares what was tested, not who committed: the earlier run must have passed every job in
// REQUIRED_JOBS on a tree that differs from this run's only in golden PNGs under GOLDENS, which only the screenshot tests
// read, and this run still verifies the screenshots. Anything else, or anything that cannot be checked, is `full`.
import { execFileSync } from 'node:child_process';
import { appendFileSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { GOLDENS } from './screenshot_changes.mjs';

/** The subject of the bot's golden commit (scripts/ci_goldens.sh `message`). */
export const GOLDEN_MESSAGE = 'test: update screenshot goldens';
export const WORKFLOW = '.github/workflows/ci.yml';
/** The artifact, and the file in it, holding `git ls-tree -r -z --full-tree HEAD` of the commit a run tests. */
export const TREE_ARTIFACT = 'tested-tree';
export const TREE_FILE = 'tested-tree.txt';
/** Every job a pull request run has besides the screenshot tests; a reused run must have passed each of them. */
export const REQUIRED_JOBS = ['Build, JVM tests and lint', 'Android 36 device tests'];
/** How long to wait for the earlier run to finish: longer than its slowest job's timeout. */
export const WAIT_MS = 80 * 60 * 1000;
export const POLL_MS = 30 * 1000;

/** The bot's golden update: its subject, a `[bot]` author (as in ci_goldens.sh `guard`) and one parent. */
export function isGoldenUpdate({ subject, author, parents }) {
  return subject === GOLDEN_MESSAGE && author.endsWith('[bot]') && parents.length === 1;
}

/** `path -> "mode type object"` from the NUL-separated output of `git ls-tree -r -z --full-tree`. */
export function parseTree(text) {
  const entries = new Map();
  for (const record of text.split('\0').filter(Boolean)) {
    const tab = record.indexOf('\t');
    if (tab < 0) throw new Error(`Unexpected ls-tree record: ${record}`);
    entries.set(record.slice(tab + 1), record.slice(0, tab));
  }
  return entries;
}

const GOLDEN = new RegExp(`^${GOLDENS}/[^/]+/.+\\.png$`);

/**
 * Whether `after` differs from `before` (both from [parseTree]) only in golden PNGs: added, changed or removed regular
 * files under [GOLDENS]. Returns `{ok, reason, changed}`.
 */
export function onlyGoldensChanged(before, after) {
  const changed = [...new Set([...before.keys(), ...after.keys()])]
    .filter(path => before.get(path) !== after.get(path)).sort();
  const other = changed.filter(path => {
    if (!GOLDEN.test(path)) return true;
    const entry = after.get(path);
    return entry !== undefined && !entry.startsWith('100644 blob ');
  });
  if (other.length > 0) {
    const shown = other.slice(0, 5).join(', ') + (other.length > 5 ? ', ...' : '');
    return { ok: false, reason: `${other.length} changed file(s) are not golden images: ${shown}.`, changed };
  }
  return { ok: true, reason: `${changed.length} golden image(s) changed and nothing else.`, changed };
}

/** Whether a finished run passed every job in [REQUIRED_JOBS] (its latest attempt). Returns `{ok, reason}`. */
export function passedRequiredJobs(jobs) {
  for (const name of REQUIRED_JOBS) {
    const job = jobs.find(it => it.name === name);
    if (!job) return { ok: false, reason: `It has no job "${name}".` };
    if (job.conclusion !== 'success') return { ok: false, reason: `Its job "${name}" ended ${job.conclusion ?? job.status}.` };
  }
  return { ok: true, reason: `It passed ${REQUIRED_JOBS.map(it => `"${it}"`).join(' and ')}.` };
}

/** The newest pull request run of this workflow among `runs` (the REST API's workflow runs), or undefined. */
export function latestRun(runs) {
  return runs.filter(it => it.path === WORKFLOW && it.event === 'pull_request')
    .sort((a, b) => Date.parse(b.created_at) - Date.parse(a.created_at))[0];
}

/**
 * Decides how this run checks its commit. `io` supplies everything outside: `event`, `head` (`{sha, expected, subject,
 * author, parents}`, where `expected` is the pull request head the event names), `tree` (this checkout's [parseTree]),
 * and the async `findRuns(sha)`, `getRun(id)`, `getJobs(id)`, `getTestedTree(id)` (a [parseTree] map or null),
 * `prHead()`, `sleep(ms)` and `now()`. Returns `{mode, reason, run}`:
 * - `full`: build and test everything, as for any other commit.
 * - `reuse`: the parent's run passed every other job on the same tree but for goldens; only the screenshots need checking.
 * - `superseded`: the parent's run did not pass and the pull request has moved on, so a newer run decides.
 */
export async function plan(io) {
  const full = reason => ({ mode: 'full', reason });
  if (io.event !== 'pull_request') return full('Not a pull request.');
  const { head } = io;
  if (head.sha !== io.expected) return full(`The checkout's head ${head.sha} is not the pull request head ${io.expected}.`);
  if (!isGoldenUpdate(head)) return full('The head commit is not a golden update by the bot.');
  const parent = head.parents[0];
  let run = latestRun(await io.findRuns(parent));
  if (!run) return full(`No CI run tested ${parent}.`);
  const which = `Run ${run.html_url} (of ${parent.slice(0, 7)})`;
  // The tree is uploaded when the run starts, so a different tree (the base branch moved) is known without waiting.
  let tested = await io.getTestedTree(run.id);
  if (tested) {
    const check = onlyGoldensChanged(tested, io.tree);
    if (!check.ok) return full(`${which} tested other content. ${check.reason}`);
  }
  const deadline = io.now() + (io.waitMs ?? WAIT_MS);
  while (run.status !== 'completed') {
    if (io.now() >= deadline) return full(`${which} did not finish in time.`);
    await io.sleep(io.pollMs ?? POLL_MS);
    run = await io.getRun(run.id);
  }
  tested ??= await io.getTestedTree(run.id);
  if (!tested) return full(`${which} left no record of the tree it tested.`);
  const check = onlyGoldensChanged(tested, io.tree);
  if (!check.ok) return full(`${which} tested other content. ${check.reason}`);
  const jobs = passedRequiredJobs(await io.getJobs(run.id));
  if (!jobs.ok) {
    const current = await io.prHead();
    if (current !== head.sha) {
      return { mode: 'superseded', reason: `${which} did not pass (${jobs.reason}) and the pull request moved on to ${current}.` };
    }
    return full(`${which} did not pass. ${jobs.reason}`);
  }
  return { mode: 'reuse', run, reason: `${which} tested the same files except the goldens. ${jobs.reason} ${check.reason}` };
}

function git(...args) {
  return execFileSync('git', args, { encoding: 'utf8', maxBuffer: 64 << 20 });
}

function gh(path, encoding = 'utf8') {
  return execFileSync('gh', ['api', path], { encoding, maxBuffer: 64 << 20 });
}

function testedTree(repo, runId) {
  const { artifacts } = JSON.parse(gh(`repos/${repo}/actions/runs/${runId}/artifacts?name=${TREE_ARTIFACT}&per_page=100`));
  const artifact = artifacts.filter(it => !it.expired)
    .sort((a, b) => Date.parse(b.created_at) - Date.parse(a.created_at))[0];
  if (!artifact) return null;
  const dir = mkdtempSync(join(tmpdir(), 'tested-tree-'));
  try {
    const zip = join(dir, 'tree.zip');
    writeFileSync(zip, gh(`repos/${repo}/actions/artifacts/${artifact.id}/zip`, 'buffer'));
    return parseTree(execFileSync('unzip', ['-p', zip, TREE_FILE], { encoding: 'utf8', maxBuffer: 64 << 20 }));
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

async function runPlan() {
  const { EVENT_NAME: event, HEAD_SHA: expected, PR_NUMBER: pr, REPO: repo } = process.env;
  let result;
  try {
    const isPullRequest = event === 'pull_request';
    const head = isPullRequest ? {
      sha: git('rev-parse', 'HEAD^2').trim(),
      subject: git('log', '-1', '--format=%s', 'HEAD^2').trim(),
      author: git('log', '-1', '--format=%an', 'HEAD^2').trim(),
      parents: git('log', '-1', '--format=%P', 'HEAD^2').trim().split(' ').filter(Boolean),
    } : null;
    result = await plan({
      event,
      expected,
      head,
      tree: isPullRequest ? parseTree(git('ls-tree', '-r', '-z', '--full-tree', 'HEAD')) : null,
      findRuns: async sha => JSON.parse(gh(`repos/${repo}/actions/runs?head_sha=${sha}&event=pull_request&per_page=100`)).workflow_runs,
      getRun: async id => JSON.parse(gh(`repos/${repo}/actions/runs/${id}`)),
      getJobs: async id => JSON.parse(gh(`repos/${repo}/actions/runs/${id}/jobs?per_page=100`)).jobs,
      getTestedTree: async id => testedTree(repo, id),
      prHead: async () => JSON.parse(gh(`repos/${repo}/pulls/${pr}`)).head.sha,
      sleep: ms => new Promise(resolve => setTimeout(resolve, ms)),
      now: () => Date.now(),
    });
  } catch (error) {
    // If in doubt, test everything.
    result = { mode: 'full', reason: `Could not check for a run to reuse (${error.message.split('\n')[0]}).` };
  }
  if (process.env.GITHUB_OUTPUT) {
    appendFileSync(process.env.GITHUB_OUTPUT,
      `mode=${result.mode}\n${result.mode === 'reuse' ? `reused-run=${result.run.html_url}\n` : ''}`);
  }
  const verdict = { full: 'Build and test everything', reuse: 'Verify the screenshots and reuse the other results',
    superseded: 'Superseded' }[result.mode];
  process.stdout.write(`${verdict}: ${result.reason}\n`);
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const [command] = process.argv.slice(2);
  if (command === 'plan') {
    await runPlan();
  } else {
    console.error('Usage: golden_reuse.mjs plan');
    process.exit(2);
  }
}
