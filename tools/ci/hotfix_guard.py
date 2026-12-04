#!/usr/bin/env python3
"""
The gate of .github/workflows/hotfix-deploy.yml: decides whether develop's head may go to the VPS
without the test shards having run on it.

WHY THIS EXISTS
---------------
The normal path (build.yml) deploys a develop commit only after the whole suite passed on it. The
hotfix path skips that run to save its ~10 minutes in an emergency, so it must not become a way to
deploy something that was never tested at all. It accepts develop's head only when every commit
that would reach the VPS came in through a merged pull request whose own `build` check passed -
the same suite, run on the pull request before the merge.

It refuses (exit 1, the reason as a ::error:: line) unless ALL of these hold:

  1. a reason was given (REASON, not blank);
  2. the run is on develop (GITHUB_REF is refs/heads/develop);
  3. EXPECTED_SHA (7 to 40 hex characters, typed by whoever started the run) is the start of the
     commit this run checked out (GITHUB_SHA), and that commit is still develop's head now;
  4. the last successful deployment to the `vps` environment is an ancestor of that head;
  5. every commit between the two belongs to a pull request merged into develop whose latest
     `build` check run on its head commit concluded `success`.

Read-only: it only calls GET endpoints of the GitHub API, with the job's GITHUB_TOKEN
(contents, pull-requests, checks and deployments: read).

    GITHUB_TOKEN=... GITHUB_REPOSITORY=owner/repo GITHUB_REF=refs/heads/develop \\
    GITHUB_SHA=<sha> EXPECTED_SHA=<sha> REASON='...' python3 tools/ci/hotfix_guard.py

Exit code 0 when every check passed, 1 when one refused, 2 when the API could not be read (which
also refuses: a gate that cannot run must not pass).
"""
import json
import os
import re
import sys
import urllib.error
import urllib.request

API = os.environ.get("GITHUB_API_URL", "https://api.github.com")
BRANCH = "develop"
ENVIRONMENT = "vps"
CHECK_NAME = "build"
# GitHub's compare endpoint lists at most 250 commits; a longer range cannot be checked commit by commit.
MAX_COMMITS = 250
# How many past deployments to look through for the last successful one.
MAX_DEPLOYMENTS = 100


class Refused(Exception):
    pass


def env(name, required=True):
    value = os.environ.get(name, "")
    if required and not value.strip():
        raise Refused(f"{name} is not set.")
    return value


def get(path):
    request = urllib.request.Request(
        f"{API}/{path}",
        headers={
            "Accept": "application/vnd.github+json",
            "Authorization": f"Bearer {env('GITHUB_TOKEN')}",
            "X-GitHub-Api-Version": "2022-11-28",
        },
    )
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            return json.load(response)
    except urllib.error.HTTPError as e:
        print(f"::error::GitHub API GET {path} failed: HTTP {e.code} {e.reason}")
        sys.exit(2)
    except urllib.error.URLError as e:
        print(f"::error::GitHub API GET {path} failed: {e.reason}")
        sys.exit(2)


def last_successful_deployment(repo):
    """The newest deployment to the environment that ever reached `success` (later ones may be inactive)."""
    deployments = get(f"repos/{repo}/deployments?environment={ENVIRONMENT}&per_page={MAX_DEPLOYMENTS}")
    for deployment in deployments:  # newest first
        statuses = get(f"repos/{repo}/deployments/{deployment['id']}/statuses?per_page=100")
        if any(status["state"] == "success" for status in statuses):
            return deployment
    raise Refused(f"No successful deployment to '{ENVIRONMENT}' among the last {MAX_DEPLOYMENTS}.")


def build_passed(repo, pr, cache):
    """Whether the pull request's latest `build` check run on its head commit concluded success."""
    head = pr["head"]["sha"]
    if head not in cache:
        runs = get(f"repos/{repo}/commits/{head}/check-runs?check_name={CHECK_NAME}&filter=latest&per_page=100")
        runs = [r for r in runs.get("check_runs", []) if (r.get("app") or {}).get("slug") == "github-actions"]
        # filter=latest already keeps one run per check suite; the newest of those is the verdict.
        runs.sort(key=lambda r: r.get("started_at") or "", reverse=True)
        cache[head] = bool(runs) and runs[0].get("status") == "completed" and runs[0].get("conclusion") == "success"
    return cache[head]


def main():
    repo = env("GITHUB_REPOSITORY")
    ref = env("GITHUB_REF")
    target = env("GITHUB_SHA").strip().lower()
    expected = env("EXPECTED_SHA").strip().lower()
    reason = env("REASON")

    # 1. A reason.
    print(f"Reason: {reason.strip()}")

    # 2. develop only.
    if ref != f"refs/heads/{BRANCH}":
        raise Refused(f"Runs only on {BRANCH}; this run is on {ref}. Start it with 'Use workflow from: {BRANCH}'.")

    # 3. The commit asked for is the one checked out, and it is still develop's head.
    if not re.fullmatch(r"[0-9a-f]{7,40}", expected):
        raise Refused(f"The sha input must be 7 to 40 hex characters, not '{expected}'.")
    if not target.startswith(expected):
        raise Refused(f"The sha input {expected} is not the commit this run checked out ({target[:12]}).")
    head = get(f"repos/{repo}/branches/{BRANCH}")["commit"]["sha"]
    if head != target:
        raise Refused(f"{target[:12]} is no longer {BRANCH}'s head ({head[:12]} is). Start a new run.")
    print(f"OK  {target[:12]} is {BRANCH}'s head.")

    # 4. What the VPS runs now, and that the head builds on it.
    deployed = last_successful_deployment(repo)
    deployed_sha = deployed["sha"]
    print(f"Last successful deployment to '{ENVIRONMENT}': {deployed_sha[:12]} ({deployed['created_at']}).")
    compare = get(f"repos/{repo}/compare/{deployed_sha}...{target}?per_page=100")
    status = compare["status"]
    if status == "identical":
        print(f"OK  {target[:12]} is already the deployed commit; nothing new to check.")
        return
    if status != "ahead":
        raise Refused(f"{target[:12]} is not a descendant of the deployed {deployed_sha[:12]} (compare: {status}).")
    total = compare["total_commits"]
    if total > MAX_COMMITS:
        raise Refused(f"{total} commits since the last deployment; more than {MAX_COMMITS} cannot be checked.")
    commits = list(compare["commits"])
    page = 2
    while len(commits) < total:
        more = get(f"repos/{repo}/compare/{deployed_sha}...{target}?per_page=100&page={page}")["commits"]
        if not more:
            break
        commits.extend(more)
        page += 1
    if len(commits) != total:
        raise Refused(f"Compare listed {len(commits)} of {total} commits; cannot check the rest.")

    # 5. Every one of them came through a merged pull request whose own build passed.
    cache = {}
    bad = []
    for commit in commits:
        sha = commit["sha"]
        title = commit["commit"]["message"].splitlines()[0][:72]
        pulls = get(f"repos/{repo}/commits/{sha}/pulls?per_page=100")
        merged = [p for p in pulls if p.get("merged_at") and p["base"]["ref"] == BRANCH]
        passed = [p for p in merged if build_passed(repo, p, cache)]
        if passed:
            print(f"OK  {sha[:12]} via #{passed[0]['number']} (build passed)  {title}")
        elif merged:
            numbers = ", ".join(f"#{p['number']}" for p in merged)
            bad.append(f"{sha[:12]} came in through {numbers}, whose '{CHECK_NAME}' check did not pass  {title}")
        else:
            bad.append(f"{sha[:12]} is not part of any pull request merged into {BRANCH}  {title}")
    if bad:
        for line in bad:
            print(f"::error::{line}")
        raise Refused(f"{len(bad)} of {total} commits since the last deployment are not covered by a passed build.")
    print(f"OK  all {total} commits since {deployed_sha[:12]} came through merged pull requests with a passed build.")


if __name__ == "__main__":
    try:
        main()
    except Refused as refused:
        print(f"::error::Hotfix deploy refused: {refused}")
        sys.exit(1)
