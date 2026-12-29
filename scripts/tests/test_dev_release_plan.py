#!/usr/bin/env python3
"""Contract tests for the Carelog DEV release skip rule (RPL-249). Standard library only.

Run with: python3 scripts/tests/test_dev_release_plan.py
"""
import os
import re
import subprocess
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.normpath(os.path.join(HERE, "..", ".."))
sys.path.insert(0, os.path.join(ROOT, "scripts"))

import dev_release_plan as plan  # noqa: E402

WORKFLOW = os.path.join(ROOT, ".github", "workflows", "dev-release.yml")
PR_CI = os.path.join(ROOT, ".github", "workflows", "dev-release-pr-ci.yml")
SHARED_PIN = "ranikun-labs/platform-infra/.github/workflows/dev-ecs-release.yml@bc75d8e8f89ae921269566b9f7db3de0e6bea9c3"


class DecideTest(unittest.TestCase):
    HEAD = "b" * 40
    BASE = "a" * 40

    def test_docs_only_skips(self):
        deploy, _ = plan.decide("push", self.BASE, self.HEAD, ["docs/runbooks/x.md", "docs/a.txt"])
        self.assertFalse(deploy)

    def test_root_markdown_skips(self):
        deploy, _ = plan.decide("push", self.BASE, self.HEAD, ["README.md", "AGENTS.md"])
        self.assertFalse(deploy)

    def test_mixed_docs_and_code_deploys(self):
        deploy, _ = plan.decide("push", self.BASE, self.HEAD, ["docs/a.md", "carelog-be/src/Main.java"])
        self.assertTrue(deploy)

    def test_nested_markdown_deploys(self):
        for path in ["carelog-be/src/main/resources/README.md", "scripts/notes.md", ".github/README.md"]:
            with self.subTest(path=path):
                deploy, _ = plan.decide("push", self.BASE, self.HEAD, [path])
                self.assertTrue(deploy)

    def test_build_config_and_workflow_deploy(self):
        for path in ["build.gradle", "settings.gradle", "gradle/wrapper/gradle-wrapper.properties", "gradlew",
                     "carelog-be/Dockerfile", ".dockerignore", "docker/rds-ca/bundle.pem",
                     "docker-compose.prod.yml", ".github/workflows/dev-release.yml", "scripts/ci/check-migrations.sh"]:
            with self.subTest(path=path):
                deploy, _ = plan.decide("push", self.BASE, self.HEAD, [path])
                self.assertTrue(deploy)

    def test_unknown_root_file_deploys(self):
        deploy, _ = plan.decide("push", self.BASE, self.HEAD, ["LICENSE"])
        self.assertTrue(deploy)

    def test_manual_run_always_deploys(self):
        deploy, _ = plan.decide("workflow_dispatch", self.BASE, self.HEAD, ["docs/a.md"])
        self.assertTrue(deploy)

    def test_no_baseline_deploys(self):
        deploy, _ = plan.decide("push", None, self.HEAD, ["docs/a.md"])
        self.assertTrue(deploy)

    def test_failed_diff_deploys(self):
        deploy, _ = plan.decide("push", self.BASE, self.HEAD, None)
        self.assertTrue(deploy)

    def test_empty_diff_and_same_sha_deploy(self):
        self.assertTrue(plan.decide("push", self.BASE, self.HEAD, [])[0])
        self.assertTrue(plan.decide("push", self.HEAD, self.HEAD, ["docs/a.md"])[0])


class PickBaselineTest(unittest.TestCase):
    def _jobs(self, mapping):
        return lambda run_id: mapping[run_id]

    def test_first_successful_record_wins_and_failed_record_is_ignored(self):
        runs = [
            {"id": 3, "head_sha": "c" * 40},
            {"id": 2, "head_sha": "b" * 40},
            {"id": 1, "head_sha": "a" * 40},
        ]
        jobs = {
            3: [{"name": plan.RECORD_JOB_NAME, "conclusion": "skipped"}],
            2: [{"name": plan.RECORD_JOB_NAME, "conclusion": "failure"}],
            1: [{"name": plan.RECORD_JOB_NAME, "conclusion": "success"}, {"name": "Release Carelog to DEV / deploy", "conclusion": "success"}],
        }
        self.assertEqual(plan.pick_baseline(runs, self._jobs(jobs)), "a" * 40)

    def test_release_job_name_is_not_a_baseline(self):
        runs = [{"id": 1, "head_sha": "a" * 40}]
        jobs = {1: [{"name": "Release Carelog to DEV / deploy", "conclusion": "success"}]}
        self.assertIsNone(plan.pick_baseline(runs, self._jobs(jobs)))


class ChangedFilesTest(unittest.TestCase):
    def _git(self, cwd, *args):
        env = dict(os.environ, GIT_AUTHOR_NAME="t", GIT_AUTHOR_EMAIL="t@example.invalid",
                   GIT_COMMITTER_NAME="t", GIT_COMMITTER_EMAIL="t@example.invalid")
        return subprocess.run(["git", *args], cwd=cwd, env=env, capture_output=True, text=True, check=True).stdout.strip()

    def _commit(self, cwd, path, text, message):
        full = os.path.join(cwd, path)
        os.makedirs(os.path.dirname(full), exist_ok=True)
        with open(full, "w", encoding="utf-8") as handle:
            handle.write(text)
        self._git(cwd, "add", "-A")
        self._git(cwd, "commit", "-q", "-m", message)
        return self._git(cwd, "rev-parse", "HEAD")

    def test_reverted_code_change_inside_range_is_still_listed(self):
        # RPL-249 review M1: a start-to-end diff would show only the docs file and skip the deploy.
        with tempfile.TemporaryDirectory() as cwd:
            self._git(cwd, "init", "-q", "-b", "dev")
            base = self._commit(cwd, "carelog-be/App.java", "v1", "base")
            self._commit(cwd, "carelog-be/App.java", "v2", "change")
            self._commit(cwd, "carelog-be/App.java", "v1", "revert")
            head = self._commit(cwd, "docs/note.md", "doc", "docs")
            changed = plan.changed_files(base, head, cwd=cwd)
            self.assertIn("carelog-be/App.java", changed)
            self.assertTrue(plan.decide("push", base, head, changed)[0])

    def test_docs_only_range_is_listed_as_docs(self):
        with tempfile.TemporaryDirectory() as cwd:
            self._git(cwd, "init", "-q", "-b", "dev")
            base = self._commit(cwd, "carelog-be/App.java", "v1", "base")
            head = self._commit(cwd, "docs/note.md", "doc", "docs")
            changed = plan.changed_files(base, head, cwd=cwd)
            self.assertEqual(changed, ["docs/note.md"])
            self.assertFalse(plan.decide("push", base, head, changed)[0])

    def test_non_ancestor_baseline_returns_none(self):
        with tempfile.TemporaryDirectory() as cwd:
            self._git(cwd, "init", "-q", "-b", "dev")
            first = self._commit(cwd, "docs/a.md", "a", "first")
            self._git(cwd, "checkout", "-q", "--orphan", "other")
            other = self._commit(cwd, "docs/b.md", "b", "other")
            self.assertIsNone(plan.changed_files(other, first, cwd=cwd))


class WorkflowContractTest(unittest.TestCase):
    def setUp(self):
        with open(WORKFLOW, encoding="utf-8") as handle:
            self.text = handle.read()
        with open(PR_CI, encoding="utf-8") as handle:
            self.pr_ci = handle.read()

    def test_record_job_name_matches_the_script(self):
        self.assertIn(f"name: {plan.RECORD_JOB_NAME}", self.text)

    def test_plan_job_exists_and_feeds_the_chain(self):
        self.assertRegex(self.text, r"\n  plan:\n")
        self.assertIn("scripts/dev_release_plan.py", self.text)
        self.assertIn("deploy: ${{ steps.decide.outputs.deploy }}", self.text)
        self.assertIn("needs.plan.outputs.deploy == 'true'", self.text)
        self.assertRegex(self.text, r"release:\n    needs: \[test, plan, migrate-run\]")
        self.assertRegex(self.text, r"migrate-build:\n    if: .*needs\.plan\.outputs\.deploy == 'true'")

    def test_record_job_runs_only_on_real_deploy(self):
        self.assertRegex(self.text, r"record-carelog:\n    name: Record Carelog DEV deploy\n    needs: \[release\]")
        for mode in ("live", "dormant", "woken"):
            self.assertIn(f"needs.release.outputs.deploy_mode == '{mode}'", self.text)
        self.assertNotIn("deploy_mode == 'skipped'", self.text)

    def test_shared_workflow_pin_is_unchanged(self):
        self.assertIn(SHARED_PIN, self.text)

    def test_required_test_job_is_not_gated_by_plan(self):
        match = re.search(r"\n  test:\n(.*?)\n  \S", self.text, re.S)
        self.assertIsNotNone(match)
        self.assertNotIn("plan", match.group(1))

    def test_pr_ci_runs_the_plan_contract_tests(self):
        self.assertIn("python3 scripts/tests/test_dev_release_plan.py", self.pr_ci)


if __name__ == "__main__":
    unittest.main(verbosity=2)
