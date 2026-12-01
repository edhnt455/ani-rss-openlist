# Project Agent Instructions (`ani-rss-openlist`)

## Release Workflow ("帮我release")

When the user asks to release (e.g. "帮我release", "release一下"):

1. **Determine version**: Read the current `<version>` from `pom.xml`. By default, increment the **last version number** (patch segment, e.g. `3.2.65` -> `3.2.66`) unless the user specifies another version. Check `git ls-remote --tags origin "refs/tags/release-*"` to ensure `release-v<version>` does not already exist; never move an existing release tag.
2. **Update version files**: Update the version in:
   - `pom.xml`
   - `ani-rss-application/pom.xml`
   - `ani-rss-ui/pom.xml`
   - `README.md` (current version / tag / ACR image reference)
   - `docker/README.md` (version / tag / ACR image example)
3. **Verify**: Run `git diff --check`, run the backend tests and `mvn -B package` (see `verification.md` for local Mockito `-javaagent` flags if needed on JDK 25+), and confirm everything passes cleanly.
4. **Commit & push `main`**:
   - Commit any pending code/doc changes with a clear Conventional Commit message, and commit the version update with `release: 发布 <version>` (or a single release commit if only release files changed).
   - Push to `origin main`.
5. **Trigger Aliyun ACR build**:
   - Create and push tag `release-v<version>`:
     ```sh
     git tag release-v<version>
     git push origin release-v<version>
     ```
   - Aliyun ACR listens for `push` webhook events matching tag `release-v$version` and builds `registry.cn-hangzhou.aliyuncs.com/skyhook-image/ani-rss-openlist:<version>`.
6. **Confirm**: Verify `origin/main` and `refs/tags/release-v<version>` point to `HEAD`, and inspect webhook deliveries / GitHub Actions status via `gh` when reporting back.
