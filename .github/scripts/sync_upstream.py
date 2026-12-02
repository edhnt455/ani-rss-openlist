#!/usr/bin/env python3
"""Prepare, transport and publish a merge of a stable ANI-RSS release."""

import argparse
import json
import os
import re
import subprocess
import tempfile
from dataclasses import asdict, dataclass
from pathlib import Path


UPSTREAM = "wushuo894/ani-rss"
UPSTREAM_URL = f"https://github.com/{UPSTREAM}.git"
MARKER = ".github/upstream-release.txt"
POMS = ("pom.xml", "ani-rss-application/pom.xml", "ani-rss-ui/pom.xml")
VERSION = r"[0-9]+\.[0-9]+\.[0-9]+"
SHA = r"[0-9a-f]{40}"
POM_VERSION = re.compile(rf"(<artifactId>ani-rss</artifactId>\s*<version>)({VERSION})(</version>)")
CANDIDATE_REF = "refs/heads/upstream-sync-candidate"
IDENTITY = ("-c", "user.name=github-actions[bot]", "-c",
            "user.email=41898282+github-actions[bot]@users.noreply.github.com")


class SyncError(Exception):
    pass


@dataclass(frozen=True)
class Plan:
    base: str
    upstream: str
    tag: str
    version: str

    def __post_init__(self):
        if not (re.fullmatch(SHA, self.base) and re.fullmatch(SHA, self.upstream)
                and re.fullmatch("v" + VERSION, self.tag) and re.fullmatch(VERSION, self.version)):
            raise SyncError("Invalid upstream release plan")

    @property
    def review_branch(self):
        return f"sync/upstream-{self.tag}"

    @property
    def release_ref(self):
        return f"refs/tags/release-v{self.version}"


def run(*args, check=True):
    result = subprocess.run(args, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if check and result.returncode:
        raise SyncError(f"{args[0]} {args[1]} failed: {result.stderr.strip() or result.stdout.strip()}")
    return result


def git(*args):
    return run("git", *args).stdout.strip()


def output(**values):
    path = os.environ.get("GITHUB_OUTPUT")
    if path:
        with Path(path).open("a", encoding="utf-8") as file:
            for name, value in values.items():
                file.write(f"{name}={value}\n")


def summarize(message):
    print(message, flush=True)
    if path := os.environ.get("GITHUB_STEP_SUMMARY"):
        with Path(path).open("a", encoding="utf-8") as file:
            file.write(f"{message}\n\n")


def is_ancestor(commit, of):
    result = run("git", "merge-base", "--is-ancestor", commit, of, check=False)
    if result.returncode not in (0, 1):
        raise SyncError(result.stderr.strip())
    return result.returncode == 0


def refs(remote, pattern):
    return {ref: sha for sha, ref in (line.split("\t", 1) for line in
                                     git("ls-remote", "--refs", remote, pattern).splitlines())}


def number(version):
    return tuple(int(part) for part in version.split("."))


def pom_version(content):
    versions = POM_VERSION.findall(content)
    if len(versions) != 1:
        raise SyncError("Expected one ANI-RSS project version in the POM")
    return versions[0][1]


def with_pom_version(content, version):
    pom_version(content)
    return POM_VERSION.sub(lambda match: match[1] + version + match[3], content)


def release_version(fork_version, upstream_version, reserved):
    major, minor, patch = max(number(fork_version), number(upstream_version))
    while f"refs/tags/release-v{major}.{minor}.{patch}" in reserved:
        patch += 1
    return f"{major}.{minor}.{patch}"


def fetch_commit(remote, tag, target_ref):
    git("fetch", "--no-tags", remote, f"+refs/tags/{tag}:{target_ref}")
    return git("rev-parse", f"{target_ref}^{{commit}}")


def find_plan():
    release = json.loads(run("gh", "api", f"repos/{UPSTREAM}/releases/latest").stdout)
    tag = release["tag_name"]
    if release["draft"] or release["prerelease"] or not re.fullmatch("v" + VERSION, tag):
        raise SyncError("Latest GitHub release does not have a stable vX.Y.Z tag")
    marker = Path(MARKER).read_text(encoding="utf-8").strip()
    if not re.fullmatch("v" + VERSION, marker):
        raise SyncError(f"Invalid tracked upstream version in {MARKER}")
    if number(tag[1:]) <= number(marker[1:]):
        summarize(f"上游最新正式版为 `{tag}`，已跟踪 `{marker}`。")
        return None

    base = git("rev-parse", "HEAD")
    upstream = fetch_commit(UPSTREAM_URL, tag, "refs/upstream-sync/target")
    if is_ancestor(upstream, base):
        summarize(f"`main` 已包含上游 `{tag}`（`{upstream}`）。")
        return None
    previous = fetch_commit(UPSTREAM_URL, marker, "refs/upstream-sync/previous")
    if not is_ancestor(previous, base) or not is_ancestor(previous, upstream):
        raise SyncError("Latest release and fork main must descend from the tracked upstream version")
    for path in POMS:
        if pom_version(git("show", f"{upstream}:{path}")) != tag[1:]:
            raise SyncError(f"Upstream tag {tag} disagrees with {path}")
    version = release_version(pom_version(git("show", f"{base}:pom.xml")), tag[1:],
                              refs("origin", "refs/tags/release-v*"))
    return Plan(base, upstream, tag, version)


def unmerged():
    return set(git("diff", "--name-only", "--diff-filter=U", "-z").split("\0")) - {""}


def write_text(path, content):
    if not Path(path).is_file() or Path(path).is_symlink():
        raise SyncError(f"Expected a regular file: {path}")
    Path(path).write_text(content, encoding="utf-8")
    git("add", "--", path)


def merge_pom_version(path, version):
    """Resolve a POM conflict only if normalizing its project version removes it."""
    with tempfile.TemporaryDirectory() as directory:
        files = []
        for stage in (2, 1, 3):
            result = run("git", "show", f":{stage}:{path}", check=False)
            if result.returncode:
                return
            try:
                content = with_pom_version(result.stdout, version)
            except SyncError:
                return
            file = Path(directory) / str(stage)
            file.write_text(content, encoding="utf-8")
            files.append(str(file))
        merged = run("git", "merge-file", "-p", *files, check=False)
        if merged.returncode == 0:
            write_text(path, merged.stdout)


def replace_docs(path, pattern, replacement):
    content = Path(path).read_text(encoding="utf-8")
    updated, count = re.subn(pattern, lambda _: replacement, content)
    if count != 1:
        raise SyncError(f"Expected one version record in {path}; update the release docs in review")
    write_text(path, updated)


def align_version_and_docs(plan):
    """Apply fork metadata after the merge, including after a review repair."""
    for path in POMS:
        write_text(path, with_pom_version(Path(path).read_text(encoding="utf-8"), plan.version))
    image = f"registry.cn-hangzhou.aliyuncs.com/skyhook-image/ani-rss-openlist:{plan.version}"
    for path, verb in (("README.md", "对应"), ("docker/README.md", "生成标签")):
        replace_docs(path, rf"当前代码版本 `{VERSION}`，发布时{verb} `release-v{VERSION}` 和(?:镜像)? `[^`]+`",
                     f"当前代码版本 `{plan.version}`，发布时{verb} `release-v{plan.version}` 和镜像 `{image}`")
    replace_docs("README.md", rf"当前基于上游 `v{VERSION}`（提交 `{SHA}`）",
                 f"当前基于上游 `{plan.tag}`（提交 `{plan.upstream}`）")


def merge(plan):
    if git("rev-parse", "HEAD") != plan.base or git("status", "--porcelain"):
        raise SyncError("Merge preparation requires a clean checkout of the planned main commit")
    result = run("git", *IDENTITY, "-c", "rerere.enabled=false", "-c", "merge.conflictStyle=merge",
                 "merge", "--no-commit", "--no-ff", plan.upstream, check=False)
    if result.returncode and not unmerged():
        raise SyncError(result.stderr.strip() or result.stdout.strip())

    # Upstream CI and release notes must not replace the fork's automation.
    fork_paths = set(git("ls-tree", "-r", "--name-only", "-z", "HEAD", "--", ".github", "UPDATE.md").split("\0"))
    deleted_conflicts = {path for path in unmerged() - fork_paths if path.startswith(".github/") or path == "UPDATE.md"}
    if deleted_conflicts:
        git("rm", "-f", "--", *sorted(deleted_conflicts))
    git("restore", "--source=HEAD", "--staged", "--worktree", "--", ".github", "UPDATE.md")
    write_text(MARKER, plan.tag + "\n")
    notes = run("git", "show", f"{plan.upstream}:UPDATE.md", check=False).stdout.strip()
    write_text("UPDATE.md", f"ANI-RSS OpenList {plan.version}，同步上游 {plan.tag}（{plan.upstream}）。\n\n"
               "保留 OpenList 合集归档、MoviePilot STRM、Emby 共用密钥和现有发布流程。\n\n"
               f"## 上游更新\n\n{notes or f'https://github.com/{UPSTREAM}/releases/tag/{plan.tag}'}\n")
    for path in unmerged().intersection(POMS):
        merge_pom_version(path, plan.version)
    return unmerged()


def make_bundle(plan, bundle, *, amend=False):
    parent_ref = "HEAD^2" if amend else "MERGE_HEAD"
    if unmerged() or git("rev-parse", parent_ref) != plan.upstream:
        raise SyncError("The planned upstream merge is not ready to commit")
    align_version_and_docs(plan)
    git("diff", "--cached", "--check")
    extra = ("--amend",) if amend else ()
    git(*IDENTITY, "commit", *extra, "-m", f"merge: 同步上游 ANI-RSS {plan.tag}")
    candidate = git("rev-parse", "HEAD")
    git("update-ref", CANDIDATE_REF, candidate)
    bundle.parent.mkdir(parents=True, exist_ok=True)
    git("bundle", "create", str(bundle), CANDIDATE_REF, f"^{plan.base}")
    output(candidate=candidate)
    return candidate


def load_bundle(bundle, candidate, plan=None):
    if not re.fullmatch(SHA, candidate):
        raise SyncError("Invalid candidate commit hash")
    git("fetch", "--no-tags", str(bundle.resolve()), CANDIDATE_REF)
    if git("rev-parse", "FETCH_HEAD^{commit}") != candidate:
        raise SyncError("Bundle commit differs from the prepared candidate")
    if plan and git("show", "-s", "--format=%P", candidate) != f"{plan.base} {plan.upstream}":
        raise SyncError("Candidate parents differ from the prepared main and upstream commits")


def prepare(bundle, conflict_report):
    plan = find_plan()
    if not plan:
        return
    output(plan=json.dumps(asdict(plan), separators=(",", ":")))
    if refs("origin", f"refs/heads/{plan.review_branch}"):
        output(state="review-existing")
        summarize(f"`{plan.tag}` 已有审查分支 `{plan.review_branch}`。")
        return
    pending = merge(plan)
    if pending:
        conflict_report.parent.mkdir(parents=True, exist_ok=True)
        conflict_report.write_text(git("status", "--short") + "\n\n"
                                   + git("diff", "--cc", "--no-ext-diff", "--no-textconv") + "\n",
                                   encoding="utf-8")
        output(state="conflict")
        summarize(f"`{plan.tag}` 需要审查 {len(pending)} 个文件的冲突，详见合并报告。")
    else:
        candidate = make_bundle(plan, bundle)
        output(state="candidate")
        summarize(f"已准备 `{plan.tag}` 的候选提交 `{candidate}`，发布版本为 `{plan.version}`。")


def publish(plan, bundle, candidate):
    load_bundle(bundle, candidate, plan)
    if git("diff", "--name-only", plan.base, candidate, "--", ".github", f":(exclude){MARKER}"):
        raise SyncError("The candidate changes the fork's GitHub automation")
    if git("show", f"{candidate}:{MARKER}") != plan.tag:
        raise SyncError("The candidate has a different upstream release marker")
    for path in POMS:
        if pom_version(git("show", f"{candidate}:{path}")) != plan.version:
            raise SyncError(f"The verified release version differs in {path}")
    if refs("origin", "refs/heads/main").get("refs/heads/main") != plan.base:
        raise SyncError("main advanced during verification; rerun synchronization on the current main")
    if refs("origin", plan.release_ref):
        raise SyncError("The release tag was created during verification; rerun to select a free version")

    # The non-forced atomic push publishes the verified commit and its ACR tag together.
    git("push", "--atomic", "origin", f"{candidate}:refs/heads/main", f"{candidate}:{plan.release_ref}")
    summarize(f"已合入上游 `{plan.tag}`（`{candidate}`），并推送 `{plan.release_ref.removeprefix('refs/tags/')}` 触发 ACR 构建。")


def open_review(plan, bundle, candidate, verification):
    branch_ref = f"refs/heads/{plan.review_branch}"
    if not refs("origin", branch_ref):
        load_bundle(bundle, candidate, plan)
        # An empty lease allows only creation and protects a reviewer branch that appears meanwhile.
        git("push", f"--force-with-lease={branch_ref}:", "origin", f"{candidate}:{branch_ref}")
    pulls = json.loads(run("gh", "pr", "list", "--state", "all", "--base", "main",
                           "--head", plan.review_branch, "--json", "url,state").stdout)
    if pulls:
        summarize(f"`{plan.tag}` 已有审查记录：{pulls[0]['url']}")
        return

    run_url = (f"{os.environ['GITHUB_SERVER_URL']}/{os.environ['GITHUB_REPOSITORY']}"
               f"/actions/runs/{os.environ['GITHUB_RUN_ID']}")
    with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8") as body:
        body.write(f"同步 [ANI-RSS {plan.tag}](https://github.com/{UPSTREAM}/releases/tag/{plan.tag})。"
                   f"候选提交需人工审查。\n\n验证结果：{verification}。\n\n[查看合并与验证日志]({run_url})\n")
        body.flush()
        result = run("gh", "pr", "create", "--draft", "--base", "main", "--head", plan.review_branch,
                     "--title", f"同步上游 ANI-RSS {plan.tag}（待审查）", "--body-file", body.name, check=False)
    if result.returncode:
        summarize(f"候选分支 `{plan.review_branch}` 已保留。请检查仓库是否允许 Actions 创建 PR。")
        raise SyncError(result.stderr.strip() or result.stdout.strip())
    output(opened="true")
    summarize(f"已创建待审 PR：{result.stdout.strip()}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("operation", choices=("prepare", "checkout", "publish", "review"))
    parser.add_argument("bundle", type=Path)
    parser.add_argument("--report", type=Path)
    parser.add_argument("--candidate", default=os.environ.get("CANDIDATE", ""))
    args = parser.parse_args()
    try:
        if args.operation == "prepare":
            if args.report is None:
                parser.error("prepare requires --report")
            prepare(args.bundle, args.report)
        elif args.operation == "checkout":
            load_bundle(args.bundle, args.candidate)
            git("switch", "--detach", args.candidate)
        else:
            plan = Plan(**json.loads(os.environ["SYNC_PLAN"]))
            if args.operation == "publish":
                publish(plan, args.bundle, args.candidate)
            else:
                open_review(plan, args.bundle, args.candidate, os.environ["VERIFICATION"])
    except (SyncError, OSError, ValueError, KeyError) as exc:
        parser.exit(1, f"Upstream sync: {exc}\n")


if __name__ == "__main__":
    main()
