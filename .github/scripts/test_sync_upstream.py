import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import repair_upstream as repair
import sync_upstream as sync


FEATURE = "ani-rss-application/src/main/java/ani/rss/Feature.java"


class SyncUpstreamTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        previous = Path.cwd()
        self.repo = self.root / "fork"
        self.repo.mkdir()
        os.chdir(self.repo)
        self.addCleanup(os.chdir, previous)
        for env in ("GITHUB_OUTPUT", "GITHUB_STEP_SUMMARY"):
            mock = patch.dict(os.environ, {env: str(self.root / env)})
            mock.start()
            self.addCleanup(mock.stop)

        sync.git("init", "-b", "upstream")
        sync.git("config", "user.name", "Local fixture")
        sync.git("config", "user.email", "test@example.invalid")
        sync.git("config", "commit.gpgsign", "false")
        sync.git("config", "core.hooksPath", ".git/hooks")
        (self.repo / ".git/hooks").mkdir(exist_ok=True)
        self.write_versions("3.3.3")
        self.write(FEATURE, "class Feature { String tool = \"upstream\"; }\n")
        self.write(".github/workflows/build.yml", "old upstream workflow\n")
        self.write("UPDATE.md", "upstream update\n")
        self.write("README.md", "# Common readme\n")
        self.commit("Common base")
        self.previous = sync.git("rev-parse", "HEAD")
        sync.git("tag", "v3.3.3")

        sync.git("switch", "-c", "main")
        self.write_versions("3.3.4")
        self.write(sync.MARKER, "v3.3.3\n")
        self.write(".github/workflows/openlist-check.yml", "fork workflow\n")
        Path(".github/workflows/build.yml").unlink()
        self.write("UPDATE.md", "fork notes\n")
        self.write("README.md", f"当前基于上游 `v3.3.3`（提交 `{self.previous}`）\n"
                   "当前代码版本 `3.3.4`，发布时对应 `release-v3.3.4` 和 `image:3.3.4`。\n")
        self.write("docker/README.md", "当前代码版本 `3.3.4`，发布时生成标签 `release-v3.3.4` 和镜像 `image:3.3.4`。\n")
        self.write(FEATURE, "class Feature { String tool = \"OpenList\"; }\n")
        self.commit("Fork customizations")
        self.base = sync.git("rev-parse", "HEAD")
        self.origin = self.root / "origin.git"
        sync.git("init", "--bare", str(self.origin))
        sync.git("remote", "add", "origin", str(self.origin))
        sync.git("push", "origin", "main", f"{self.base}:refs/tags/release-v3.3.5")

    def write(self, path, content):
        file = Path(path)
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(content, encoding="utf-8")

    def write_versions(self, version):
        for path in sync.POMS:
            self.write(path, f"<project>\n  <artifactId>ani-rss</artifactId>\n  <version>{version}</version>\n</project>\n")

    def commit(self, message):
        sync.git("add", "-A")
        sync.git("commit", "-m", message)

    def incoming(self, *, conflict=False):
        sync.git("switch", "upstream")
        self.write_versions("3.3.5")
        self.write(".github/workflows/build.yml", "new upstream workflow\n")
        self.write(".github/workflows/upstream-only.yml", "another upstream workflow\n")
        self.write("UPDATE.md", "New upstream features\n")
        self.write("new-upstream-file.txt", "Newest stable release\n")
        if conflict:
            self.write(FEATURE, "class Feature { String tool = \"new upstream\"; }\n")
        self.commit("Upcoming upstream release")
        upstream = sync.git("rev-parse", "HEAD")
        sync.git("tag", "-a", "v3.3.5", "-m", "Stable release")
        sync.git("switch", "main")
        return upstream

    def plan(self, tag):
        def latest_release(*args, **kwargs):
            if args[:2] == ("gh", "api"):
                return subprocess.CompletedProcess(args, 0, json.dumps({
                    "tag_name": tag, "draft": False, "prerelease": False,
                }), "")
            return original(*args, **kwargs)

        original = sync.run
        with patch.object(sync, "UPSTREAM_URL", str(self.repo)), patch.object(sync, "run", latest_release):
            return sync.find_plan()

    def test_latest_stable_is_already_tracked(self):
        self.assertIsNone(self.plan("v3.3.3"))
        self.assertEqual(sync.git("status", "--porcelain"), "")

    def test_clean_candidate_preserves_fork_ci_and_publishes_exact_verified_commit(self):
        upstream = self.incoming()
        plan = self.plan("v3.3.5")
        self.assertEqual(plan, sync.Plan(self.base, upstream, "v3.3.5", "3.3.6"))
        self.assertEqual(sync.merge(plan), set())
        self.assertTrue(Path(".github/workflows/openlist-check.yml").is_file())
        self.assertFalse(Path(".github/workflows/build.yml").exists())
        self.assertFalse(Path(".github/workflows/upstream-only.yml").exists())
        self.assertIn("OpenList", Path(FEATURE).read_text())
        bundle = self.root / "candidate.bundle"
        candidate = sync.make_bundle(plan, bundle)

        sync.git("clone", "--branch", "main", str(self.origin), str(self.root / "publisher"))
        os.chdir(self.root / "publisher")
        with self.assertRaisesRegex(sync.SyncError, "Bundle commit differs"):
            sync.load_bundle(bundle, self.base)
        sync.publish(plan, bundle, candidate)
        self.assertEqual(sync.refs("origin", "refs/heads/main"), {"refs/heads/main": candidate})
        self.assertEqual(sync.refs("origin", "refs/tags/release-v*"), {
            "refs/tags/release-v3.3.5": self.base, "refs/tags/release-v3.3.6": candidate,
        })
        self.assertIn("3.3.6", sync.git("show", f"{candidate}:docker/README.md"))
        self.assertEqual(sync.git("show", f"{candidate}:{sync.MARKER}"), "v3.3.5")

    def test_rejected_release_tag_does_not_move_main(self):
        self.incoming()
        plan = self.plan("v3.3.5")
        self.assertEqual(sync.merge(plan), set())
        bundle = self.root / "candidate.bundle"
        candidate = sync.make_bundle(plan, bundle)
        hook = self.origin / "hooks/update"
        hook.write_text('#!/bin/sh\n[ "$1" != refs/tags/release-v3.3.6 ]\n')
        hook.chmod(0o755)
        sync.git("--git-dir", str(self.origin), "config", "core.hooksPath", str(hook.parent))
        with self.assertRaisesRegex(sync.SyncError, "git push failed"):
            sync.publish(plan, bundle, candidate)
        self.assertEqual(sync.refs("origin", "refs/heads/main"), {"refs/heads/main": self.base})
        self.assertEqual(sync.refs("origin", plan.release_ref), {})

    def test_ai_repair_of_real_conflict_only_produces_review_branch(self):
        upstream = self.incoming(conflict=True)
        plan = self.plan("v3.3.5")
        self.assertEqual(sync.merge(plan), {FEATURE})
        files = repair.sources({FEATURE}, {FEATURE}, "")
        with self.assertRaisesRegex(sync.SyncError, "unexpected"):
            repair.apply_proposal({"files": [{"path": ".github/workflows/upstream-sync.yml", "edits": []}]},
                                  files, {FEATURE})
        with self.assertRaisesRegex(sync.SyncError, "conflict markers"):
            repair.apply_proposal({"files": [{"path": FEATURE, "edits": []}]}, files, {FEATURE})
        repair.apply_proposal({"files": [{"path": FEATURE, "edits": [{
            "old": files[FEATURE], "new": 'class Feature { String tool = "OpenList + upstream"; }\n',
        }]}]}, files, {FEATURE})
        bundle = self.root / "repair.bundle"
        candidate = sync.make_bundle(plan, bundle)
        self.assertEqual(sync.git("show", "-s", "--format=%P", candidate), f"{self.base} {upstream}")

        allowed_to_open = False

        def github(*args, **kwargs):
            if args[:3] == ("gh", "pr", "list"):
                return subprocess.CompletedProcess(args, 0, "[]", "")
            if args[:3] == ("gh", "pr", "create"):
                self.assertIn("--draft", args)
                self.assertIn("未通过", Path(args[-1]).read_text())
                if not allowed_to_open:
                    return subprocess.CompletedProcess(args, 1, "", "Workflow cannot create pull requests")
                return subprocess.CompletedProcess(args, 0, "https://example.invalid/pull/1", "")
            return original(*args, **kwargs)

        original = sync.run
        with patch.object(sync, "run", github), patch.dict(os.environ, {
            "GITHUB_SERVER_URL": "https://example.invalid", "GITHUB_REPOSITORY": "fork/repo", "GITHUB_RUN_ID": "123",
        }):
            with self.assertRaisesRegex(sync.SyncError, "cannot create pull requests"):
                sync.open_review(plan, bundle, candidate, "AI 候选未通过完整验证")
            allowed_to_open = True
            sync.open_review(plan, None, "", "AI 候选未通过完整验证")
        self.assertEqual(sync.refs("origin", "refs/heads/main"), {"refs/heads/main": self.base})
        self.assertEqual(sync.refs("origin", f"refs/heads/{plan.review_branch}"),
                         {f"refs/heads/{plan.review_branch}": candidate})
        self.assertEqual(sync.refs("origin", plan.release_ref), {})


if __name__ == "__main__":
    unittest.main()
