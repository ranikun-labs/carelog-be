#!/usr/bin/env python3
"""Decide whether the Carelog DEV release chain should deploy (RPL-249). Fail-safe: any doubt means deploy.

Used by the `plan` job of .github/workflows/dev-release.yml. Output is `deploy=true|false` appended to $GITHUB_OUTPUT
when set, and the reason is printed to stdout.

Rules:
- Only a push to dev can be skipped. A manual run (workflow_dispatch) always deploys.
- No recorded baseline, baseline not an ancestor of head, diff failure, empty diff, or baseline == head: deploy.
- The chain is skipped only when every changed path since the baseline is unrelated to the running server:
  - docs/ (any file), or
  - a markdown file at the repository root (no "/" in the path).
  Everything else deploys, including carelog-be/, gradle files, build and docker configuration, docker/, scripts/,
  .github/ and .dockerignore. Unknown paths deploy.

Baseline: the head SHA of the last completed push run of dev-release.yml on dev whose record job
("Record Carelog DEV deploy") concluded success. A record job runs only when the shared release job reported a real
deploy (deploy_mode live, dormant or woken). A skipped chain (docs-only, migration gate, superseded) records nothing,
so the baseline stays at the last real deploy and the next push diffs against it.

The changed paths are every commit in baseline..head, not only the start-to-end diff. A start-to-end diff hides a
change that was reverted inside the range, so a deploy that must happen would be skipped (see RPL-249 review M1).
`-m` lists the paths of merge commits against each parent.

Deploy outcome (RPL-249 follow-up): python3 scripts/dev_release_plan.py outcome, env PLAN_DEPLOY, RELEASE_RESULT,
DEPLOY_MODE, DEPLOY_ENABLED. Exit 1 means the run must show as failed.

Run the self-test with: python3 scripts/tests/test_dev_release_plan.py
"""
import json
import os
import subprocess
import sys

RECORD_JOB_NAME = "Record Carelog DEV deploy"
WORKFLOW_FILE = "dev-release.yml"
UNRELATED_PREFIXES = ("docs/",)


def is_unrelated(path):
    """True only for documentation that the running server does not read."""
    if path.startswith(UNRELATED_PREFIXES):
        return True
    return "/" not in path and path.endswith(".md")


def decide(event, baseline, head, changed):
    """Return (deploy: bool, reason: str). `changed` is a list of paths, or None when the diff failed."""
    if event != "push":
        return True, f"event {event!r} is not a push: deploy"
    if not baseline:
        return True, "no recorded Carelog deploy: deploy"
    if baseline == head:
        return True, "baseline equals head: deploy to be safe"
    if changed is None:
        return True, "baseline is not an ancestor of head or the diff failed: deploy"
    if not changed:
        return True, "empty diff reported: deploy to be safe"
    for path in changed:
        if not is_unrelated(path):
            return True, f"changed path outside docs: {path}"
    return False, "only docs/ and root markdown changed since the last recorded Carelog deploy"


def is_ancestor(base, head, cwd=None):
    result = subprocess.run(
        ["git", "merge-base", "--is-ancestor", base, head],
        capture_output=True, text=True, check=False, cwd=cwd,
    )
    return result.returncode == 0


def changed_files(base, head, cwd=None):
    """Paths touched by any commit in base..head, or None when base is not an ancestor or git fails."""
    if not base or not head:
        return None
    if not is_ancestor(base, head, cwd=cwd):
        return None
    result = subprocess.run(
        ["git", "log", "--format=", "--name-only", "--no-renames", "-m", f"{base}..{head}"],
        capture_output=True, text=True, check=False, cwd=cwd,
    )
    if result.returncode != 0:
        return None
    seen = {}
    for line in result.stdout.splitlines():
        path = line.strip()
        if path:
            seen.setdefault(path, None)
    return list(seen)


def pick_baseline(runs, jobs_for, record_name=RECORD_JOB_NAME):
    """Head SHA of the first run (newest first) whose record job concluded success, or None.

    `runs` is the `workflow_runs` list from the GitHub API. `jobs_for(run_id)` returns that run's `jobs` list.
    Only the exact record job name counts. Release job names do not, and a failed run is never a baseline.
    """
    for run in runs:
        for job in jobs_for(run["id"]):
            if job.get("name") == record_name and job.get("conclusion") == "success":
                return run.get("head_sha")
    return None


def gh_json(path):
    result = subprocess.run(["gh", "api", path], capture_output=True, text=True, check=True)
    return json.loads(result.stdout)


def last_success_sha(repo):
    """Baseline lookup over the newest 30 completed push runs. Raises on an API error; the caller deploys then."""
    runs = gh_json(
        f"repos/{repo}/actions/workflows/{WORKFLOW_FILE}/runs?branch=dev&event=push&status=completed&per_page=30"
    )
    return pick_baseline(
        runs.get("workflow_runs", []),
        lambda run_id: gh_json(f"repos/{repo}/actions/runs/{run_id}/jobs?per_page=100").get("jobs", []),
    )


def outcome(plan_deploy, release_result, deploy_mode, deploy_enabled):
    """Return (ok: bool, message: str) for the Carelog DEV deploy outcome job (RPL-249 follow-up).

    Intentional no-deploy is a pass: docs-only change (plan said no) or a manual run with deploy_enabled=false.
    The shared workflow reports success even when it skipped the deploy, so the release result alone is not proof.
    Any doubt is a failure: an unknown plan result, a skipped or failed release, an empty or unknown deploy_mode.
    """
    if plan_deploy == "false":
        return True, "docs-only change: DEV deploy intentionally not run (배포 안 함, 정상)"
    if plan_deploy != "true":
        return False, "plan result unknown (배포 확인 안 됨)"
    if release_result in ("failure", "cancelled"):
        return False, f"release {release_result} (배포 실패)"
    if release_result != "success":
        return False, f"release did not run ({release_result or 'empty'}) (배포 확인 안 됨)"
    if deploy_mode in ("live", "dormant", "woken"):
        return True, f"deploy_mode={deploy_mode} (배포 확인 또는 등록됨)"
    if deploy_mode == "skipped":
        return False, "deploy_mode=skipped: 배포 안 됨 (DB 변경 대기 또는 더 최신 커밋에 밀림)"
    if deploy_mode in ("", None) and deploy_enabled != "true":
        return True, "manual run with deploy_enabled=false: DEV deploy intentionally not run (배포 안 함, 정상)"
    return False, f"deploy_mode empty or unknown ({deploy_mode or 'empty'}): 배포 확인 안 됨"


def main():
    if sys.argv[1:] == ["outcome"]:
        ok, message = outcome(
            os.environ.get("PLAN_DEPLOY", ""), os.environ.get("RELEASE_RESULT", ""),
            os.environ.get("DEPLOY_MODE", ""), os.environ.get("DEPLOY_ENABLED", ""),
        )
        print(("PASS: " if ok else "FAIL: ") + message)
        return 0 if ok else 1
    event = os.environ.get("GITHUB_EVENT_NAME", "")
    head = os.environ.get("GITHUB_SHA", "")
    repo = os.environ.get("GITHUB_REPOSITORY", "")
    try:
        baseline = last_success_sha(repo) if event == "push" else None
        changed = changed_files(baseline, head) if baseline else None
        deploy, reason = decide(event, baseline, head, changed)
    except Exception as failure:  # fail-safe: any lookup error means deploy
        deploy, reason = True, f"lookup failed ({type(failure).__name__}): deploy"
    line = f"deploy={'true' if deploy else 'false'}"
    print(f"{line}  # {reason}")
    output_path = os.environ.get("GITHUB_OUTPUT")
    if output_path:
        with open(output_path, "a", encoding="utf-8") as handle:
            handle.write(line + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
