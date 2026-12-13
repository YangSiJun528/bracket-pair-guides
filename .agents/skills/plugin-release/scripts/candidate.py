"""Stage a tagged plugin build locally or verify it against a tested SHA-256."""

import argparse
import hashlib
import io
import re
import subprocess
from pathlib import Path
from xml.etree import ElementTree
from zipfile import ZipFile


def require(condition, message):
    if not condition:
        raise SystemExit(message)


def git(*args):
    return subprocess.check_output(["git", *args], text=True).strip()


def check_checkout(commit):
    require(git("rev-parse", "HEAD") == commit, "Check out the beta commit first")
    changes = git("status", "--porcelain", "--", ".", ":(exclude).lavish", ":(exclude)outputs")
    require(not changes, "Commit changes before testing the beta tag")


def release_notes(version):
    changelog = Path("CHANGELOG.md").read_text(encoding="utf-8")
    sections = re.split(r"^## ", changelog, maxsplit=2, flags=re.MULTILINE)
    require(len(sections) > 1, "Missing changelog entry")
    heading, _, notes = sections[1].partition("\n")
    require(heading.strip() == version and notes.strip(), "Update the first changelog entry")
    return notes.strip() + "\n"


def check_plugin(data, version):
    with ZipFile(io.BytesIO(data)) as archive:
        require(archive.testzip() is None, "Corrupt plugin ZIP")
        require(not any("visual-test-bridge" in f for f in archive.namelist()), "Driver bridge in ZIP")
        jar = archive.read(f"bracket-pair-guides/lib/plugin-{version}.jar")
    with ZipFile(io.BytesIO(jar)) as plugin:
        xml = ElementTree.fromstring(plugin.read("META-INF/plugin.xml"))
    require(xml.findtext("id") == "com.sijunyang.bracketpairguides", "Wrong plugin")
    require(xml.findtext("version") == version, "Wrong plugin version")
    notes = xml.findtext("change-notes", "").strip()
    require(notes.startswith(f"<p><b>{version}</b></p>"), "Update Marketplace change notes")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["prepare", "verify"])
    parser.add_argument("tag")
    parser.add_argument("--sha256", help="Digest recorded when testing the candidate")
    args = parser.parse_args()
    match = re.fullmatch(r"(\d+\.\d+\.\d+)-beta\.[1-9]\d*", args.tag)
    require(match, "Expected X.Y.Z-beta.N")
    version = match[1]
    commit = git("rev-parse", "--verify", f"refs/tags/{args.tag}^{{commit}}")
    check_checkout(commit)
    properties = Path("gradle.properties").read_text(encoding="utf-8")
    versions = re.findall(r"^version[ \t]*=[ \t]*(\S+)", properties, re.MULTILINE)
    require(versions == [version], "Tag and Gradle version disagree")

    directory = Path("build/releases") / args.tag
    name = f"bracket-pair-guides-{version}.zip"
    files = {"notes.md": release_notes(version), "commit.txt": commit + "\n"}
    preparing = args.action == "prepare"
    if preparing:
        require(not directory.exists(), "Candidate exists. Verify it or use a new beta tag.")
        subprocess.run(["./gradlew", "ciCheck"], check=True)
        check_checkout(commit)
        data = (Path("plugin/build/distributions") / name).read_bytes()
    else:
        require(args.sha256, "Supply --sha256 from the tested ZIP")
        data = (directory / name).read_bytes()
    check_plugin(data, version)
    digest = hashlib.sha256(data).hexdigest()
    files[name + ".sha256"] = f"{digest}  {name}\n"
    if preparing:
        directory.mkdir(parents=True)
        (directory / name).write_bytes(data)
        for path, content in files.items():
            (directory / path).write_bytes(content.encode())
    else:
        require(digest == args.sha256, "ZIP differs from the tested build")
        for path, content in files.items():
            require((directory / path).read_bytes() == content.encode(), f"Mismatch in {path}")
    print(commit, directory / name, digest, sep="\n")


if __name__ == "__main__":
    main()
