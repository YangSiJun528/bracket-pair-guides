---
name: plugin-release
description: Prepare a Bracket Pair Guides beta tag, write JetBrains Marketplace notes, test the ZIP or publish an approved build to GitHub Releases.
---

# Bracket Pair Guides release

1. **Write.** Compare with the last shipped version. Set `version` in `gradle.properties`. Start `CHANGELOG.md` with `## X.Y.Z`. Mirror the fixes and limitations in [plugin.xml](../../../plugin/src/main/resources/META-INF/plugin.xml) under `<change-notes>`. Start the CDATA with `<p><b>X.Y.Z</b></p>` and use a simple HTML list. Write short English bullets about triggers and visible effects. Check the [listing](https://plugins.jetbrains.com/docs/marketplace/best-practices-for-listing.html), minimum IDE and support claims. Refresh screenshots when the UI changes.
2. **Tag locally.** Commit the changes. Keep the ZIP version at `X.Y.Z`. Run `git tag -a X.Y.Z-beta.1 -m "Test X.Y.Z beta 1"`. Increment the beta number for fixes.
3. **Prepare.** With JDK 21 at the repo root, run `python3 .agents/skills/plugin-release/scripts/candidate.py prepare X.Y.Z-beta.1`. This runs `ciCheck` and stages the ZIP, checksum, notes and commit in `build/releases/<tag>/`.
4. **Test.** Run [Plugin Verifier](../../../docs/guide_testing.md#verify-the-distribution) and [Linux Driver](../../../docs/guide_visual_testing.md) on that build. Only Driver uses a bridge. Install the staged ZIP in a clean IDE for [manual QA](../../../docs/guide_manual_qa.md) and bug reproductions. Report the tested SHA-256 and any gaps. Stop here for local requests.

## GitHub release

Only after explicit authorization, successful tests and approval of that build, run the same script on the beta commit with `verify <tag> --sha256 <tested-digest>`. Confirm the commit is on GitHub, CI passed and the final tag is unused. From the staged directory run

```sh
gh-axi release create X.Y.Z --target "$(cat commit.txt)" --title "Bracket Pair Guides X.Y.Z" \
  --notes-file notes.md bracket-pair-guides-X.Y.Z.zip bracket-pair-guides-X.Y.Z.zip.sha256
```

Verify the published tag and downloaded checksum. Hand the identical ZIP to the maintainer for manual Marketplace upload.
