"""Exact disjoint fresh-clone binding; stdlib/Git only, no runtime authority."""
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import subprocess
from clients import Blocked

COMPONENTS = {"471": "1d905072f037fd469319f215b2964313658c096a",
              "470": "77bf1a2f2f106022c99e317f7df617cf14d8faa5",
              "468": "fc99c1ca1e90276dc1e1bb9c272adb9bf5ada48f",
              "467": "7d634bbba28dd4ab49703b0763f32e818bef1e11",
              "448": "7a2cf8018b5bce5985b81f0bd2de551e1dd38377",
              "460": "1be70b24d5edc131547e2f060bd5c6263e50a244",
              "461": "4e80be0a29a33f8e65188b5bfa62abd388ec36c1",
              "457": "795e7a8ad6a7dc7f7d6e41d762c9c31783c9ef1d"}
DIRECTORIES = ("tests/poc_lab/", "tests/poc_lab_a/")


def git(root, *args):
    result = subprocess.run(["git", "--no-optional-locks", "-c", "core.fsmonitor=false", "-c", "core.untrackedCache=false",
                             "-c", "core.filemode=true", "-C", str(root), *args], capture_output=True, timeout=15)
    if result.returncode:
        raise Blocked("source identity command failed")
    return result.stdout.decode()


def sha(value):
    if not isinstance(value, str) or not re.fullmatch(r"[0-9a-f]{40}", value):
        raise Blocked("full40-hex source identity required")
    return value


def fresh(root, expected):
    root = Path(root)
    protected = (Path("/home/gagan/nms"), Path("/home/gagan/amrudai-evidence/runtime"))
    if (not root.is_absolute() or root != root.resolve() or any(root == p or root.is_relative_to(p) for p in protected)
            or not (root / ".git").is_dir() or (root / ".git").is_symlink()):
        raise Blocked("separate canonical-path fresh clone required; no protected/shared worktree")
    if git(root, "rev-parse", "HEAD").strip() != sha(expected) or git(root, "status", "--porcelain", "--untracked-files=all").strip():
        raise Blocked("source SHA mismatch or dirty/untracked source")
    if (any(row and not row.startswith("H ") for row in git(root, "ls-files", "-v", "-z").split("\0"))
            or git(root, "ls-files", "--others", "--ignored", "--exclude-standard", "-z")):
        raise Blocked("hidden index flags or ignored/untracked source artifacts refuse")
    if sum(line.startswith("worktree ") for line in git(root, "worktree", "list", "--porcelain").splitlines()) != 1:
        raise Blocked("source clone shares worktrees")
    # Compare actual bytes with Git blobs too: status alone can miss same-size
    # edits with restored mtimes or assume-unchanged/index optimisations.
    total = 0
    for row in git(root, "ls-tree", "-rz", expected).split("\0"):
        if not row:
            continue
        meta, name = row.split("\t", 1)
        mode, kind, wanted = meta.split()
        p = root / name
        if kind != "blob" or p.parent.resolve() != p.parent:
            raise Blocked("submodule or source-parent symlink is not admitted")
        info = p.lstat()
        if mode == "120000":
            if not p.is_symlink() or not p.resolve().is_relative_to(root):
                raise Blocked("tracked symlink changed or escapes source clone")
            data = os.readlink(p).encode()
        else:
            if mode not in ("100644", "100755") or not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
                raise Blocked("source mode differs from tracked regular file")
            if bool(info.st_mode & 0o111) != (mode == "100755") or info.st_size > 16 * 1024 * 1024:
                raise Blocked("source mode/size exceeds exact-tree bounds")
            data = p.read_bytes()
        total += len(data)
        if total > 256 * 1024 * 1024 or hashlib.sha1(b"blob " + str(len(data)).encode() + b"\0" + data).hexdigest() != wanted:
            raise Blocked("source bytes differ from Git tree or exceed bounded inventory")
    return git(root, "rev-parse", "HEAD^{tree}").strip()


def source_files(root, head):
    rows = git(root, "ls-tree", "-rz", sha(head), "--", *DIRECTORIES).split("\0")
    files = {}
    for row in rows:
        if not row:
            continue
        metadata, name = row.split("\t", 1)
        mode, kind, _ = metadata.split()
        path = root / name
        if (mode not in ("100644", "100755") or kind != "blob" or not name.startswith(DIRECTORIES)
                or ".." in Path(name).parts or path.resolve() != path or not path.is_file()):
            raise Blocked("manifest source path/mode is not an admitted regular file")
        info = path.lstat()
        if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or info.st_size > 2 * 1024 * 1024:
            raise Blocked("manifest source file exceeds regular-file bounds")
        if bool(info.st_mode & 0o111) != (mode == "100755"):
            raise Blocked("source executable mode differs from Git")
        files[name] = {"mode": mode, "sha256": hashlib.sha256(path.read_bytes()).hexdigest()}
    if not files or len(files) > 300:
        raise Blocked("empty or oversized harness source inventory")
    return files


def manifest_bytes(value):
    return (json.dumps(value, sort_keys=True, indent=2, allow_nan=False) + "\n").encode()


def build_manifest(product_root, harness_root, candidate, harness_commit):
    product_root, harness_root = Path(product_root), Path(harness_root)
    if product_root == harness_root or product_root.is_relative_to(harness_root) or harness_root.is_relative_to(product_root):
        raise Blocked("product and harness clones must be disjoint")
    candidate_tree = fresh(product_root, candidate)
    harness_tree = fresh(harness_root, harness_commit)
    for component in COMPONENTS.values():
        git(harness_root, "merge-base", "--is-ancestor", component, harness_commit)
    return {"schema": "POC_FIRST_SESSION_SOURCE_V1", "candidate_commit": candidate,
            "candidate_tree": candidate_tree, "harness_commit": harness_commit, "harness_tree": harness_tree,
            "components": dict(COMPONENTS), "files": source_files(harness_root, harness_commit)}


class SourceBinding:
    def __init__(self, product_root, harness_root, manifest_path, expected_sha256):
        self.product_root, self.harness_root = Path(product_root), Path(harness_root)
        self.manifest_path, self.expected_sha256 = Path(manifest_path), expected_sha256
        self.manifest = None

    def verify(self):
        p = self.manifest_path
        if (not isinstance(self.expected_sha256, str) or not re.fullmatch(r"[0-9a-f]{64}", self.expected_sha256)
                or p.is_symlink() or not p.is_file() or p.stat().st_nlink != 1 or p.stat().st_size > 2 * 1024 * 1024):
            raise Blocked("pinned bounded regular source manifest required")
        raw = p.read_bytes()
        if hashlib.sha256(raw).hexdigest() != self.expected_sha256:
            raise Blocked("source manifest pin mismatch")
        try:
            manifest = json.loads(raw)
            expected = build_manifest(self.product_root, self.harness_root, manifest["candidate_commit"], manifest["harness_commit"])
        except (ValueError, KeyError, TypeError):
            raise Blocked("invalid source manifest") from None
        if manifest != expected or raw != manifest_bytes(manifest):
            raise Blocked("manifest is incomplete, noncanonical or differs from exact source")
        self.manifest = manifest
        return manifest

    def require_approval(self, body):
        value = self.verify()
        quoted = "\n".join(line.lstrip()[1:] for line in body.splitlines() if line.lstrip().startswith(">"))
        if any(pin not in quoted for pin in (value["candidate_commit"], value["harness_commit"], self.expected_sha256)):
            raise Blocked("Founder quote must bind product, harness and source-manifest digest")
