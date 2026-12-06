// Audits the SHA pins of GitHub Actions in workflow files.
//
// Usage: node .github/scripts/action-pins.mjs .github/workflows/*.yml
//
// For every `uses: owner/repo/path@<40 hex> # vN` it prints the release tag
// the pin is and the newest release of the same major line with that
// release's commit SHA (an annotated tag is dereferenced to its commit).
// Exit code 1 when any pin is behind or is not a release commit — the nightly
// run reports it (heavy.yml, `action-pin-audit`); the orchestrator then bumps
// the pin by hand in a reviewed change. Read-only: `gh api` against the
// actions' public repositories (needs GH_TOKEN for the rate limit).
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';

function gh(args) {
  return JSON.parse(execFileSync('gh', ['api', ...args], { encoding: 'utf8' }));
}

function versionKey(tag) {
  return tag.replace(/^v/, '').split('.').map((part) => Number(part) || 0);
}

function compareVersions(a, b) {
  const left = versionKey(a);
  const right = versionKey(b);
  for (let i = 0; i < Math.max(left.length, right.length); i += 1) {
    const difference = (left[i] ?? 0) - (right[i] ?? 0);
    if (difference !== 0) return difference;
  }
  return 0;
}

function commitOf(ownerRepo, ref) {
  if (ref.object.type === 'commit') return ref.object.sha;
  const tag = gh([`repos/${ownerRepo}/git/tags/${ref.object.sha}`]);
  return tag.object.sha;
}

const pins = new Map();
for (const file of process.argv.slice(2)) {
  const source = readFileSync(file, 'utf8');
  const pattern = /uses:\s*([\w.-]+\/[\w.-]+(?:\/[\w./-]+)?)@([0-9a-f]{40})\s*(?:#\s*(v\d+))?/g;
  for (const match of source.matchAll(pattern)) {
    const key = `${match[1]}@${match[2]}`;
    if (!pins.has(key)) pins.set(key, { action: match[1], sha: match[2], major: match[3], files: new Set() });
    pins.get(key).files.add(file);
  }
}

const releaseTags = new Map();
function releasesOf(ownerRepo, major) {
  const key = `${ownerRepo}#${major}`;
  if (!releaseTags.has(key)) {
    const refs = gh([`repos/${ownerRepo}/git/matching-refs/tags/${major}`]);
    const sameMajor = new RegExp(`^${major}(\\.\\d+)*$`);
    const tags = new Map();
    for (const ref of refs) {
      const name = ref.ref.replace('refs/tags/', '');
      if (sameMajor.test(name)) tags.set(name, ref);
    }
    releaseTags.set(key, tags);
  }
  return releaseTags.get(key);
}

let notCurrent = 0;
for (const pin of pins.values()) {
  const [owner, repo] = pin.action.split('/');
  const ownerRepo = `${owner}/${repo}`;
  if (!pin.major) {
    console.log(`${pin.action}  ${pin.sha}  NO MAJOR COMMENT  in ${[...pin.files].join(', ')}`);
    notCurrent += 1;
    continue;
  }
  let tags;
  try {
    tags = releasesOf(ownerRepo, pin.major);
  } catch (error) {
    console.log(`${pin.action}  ${pin.sha}  ERROR ${error.message.split('\n')[0]}`);
    notCurrent += 1;
    continue;
  }
  let pinnedTag = null;
  for (const [name, ref] of tags) {
    if (ref.object.sha === pin.sha || commitOf(ownerRepo, ref) === pin.sha) {
      pinnedTag = name;
      break;
    }
  }
  const latest = [...tags.keys()].sort(compareVersions).at(-1);
  const latestCommit = latest ? commitOf(ownerRepo, tags.get(latest)) : null;
  const status = pinnedTag === null ? 'NOT A RELEASE COMMIT' : latestCommit === pin.sha ? 'current' : 'BEHIND';
  if (status !== 'current') notCurrent += 1;
  console.log(
    `${pin.action}  pinned=${pin.sha}  is=${pinnedTag ?? 'no release tag'}  ` +
      `latest ${pin.major}=${latest ?? '?'} (${latestCommit})  ${status}  in ${[...pin.files].join(', ')}`,
  );
}
console.log(`pins: ${pins.size}, not current: ${notCurrent}`);
process.exit(notCurrent > 0 ? 1 : 0);
