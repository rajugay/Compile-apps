#!/usr/bin/env python3
"""Local build dashboard for My-Android-Projects.

Uses the already-authenticated `gh` CLI. No tokens are stored by this app.
Open http://127.0.0.1:8787 after starting.
"""
import json, os, re, shlex, subprocess, sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

WORKSPACE = Path(os.environ.get("WORKSPACE", str(Path(__file__).resolve().parents[2])))
WEB = Path(__file__).resolve().parent / "web"
HOST = os.environ.get("HOST", "127.0.0.1")
PORT = int(os.environ.get("PORT", "8787"))
WORKFLOW = "Build Android Project (Manual)"
CATEGORIES = ("Apps", "Games", "Websites", "Other")


def run(cmd, timeout=90):
    p = subprocess.run(cmd, cwd=str(WORKSPACE), capture_output=True, text=True, timeout=timeout)
    return {"ok": p.returncode == 0, "code": p.returncode, "out": p.stdout.strip(), "err": p.stderr.strip()}


def gh_repo():
    r = run(["git", "remote", "get-url", "origin"])
    if not r["ok"]:
        return None
    url = r["out"]
    m = re.search(r"github\.com[:/]([^/]+)/([^/.]+)(\.git)?$", url)
    return f"{m.group(1)}/{m.group(2)}" if m else None


def list_projects():
    projects = []
    for cat in CATEGORIES:
        base = WORKSPACE / cat
        if not base.is_dir():
            continue
        for d in sorted(base.iterdir()):
            if not d.is_dir():
                continue
            # detect quick type
            ptype = "unknown"
            if (d / "pubspec.yaml").exists():
                ptype = "flutter"
            elif (d / "package.json").exists() and ((d / "android").exists() or (d / "app.json").exists()):
                ptype = "react-native"
            elif (d / "capacitor.config.ts").exists() or (d / "capacitor.config.json").exists() or (d / "capacitor.config.js").exists():
                ptype = "capacitor"
            elif (d / "config.xml").exists() and (d / "www").exists():
                ptype = "cordova"
            elif (d / "gradlew").exists() or (d / "settings.gradle").exists() or (d / "settings.gradle.kts").exists() or (d / "android" / "gradlew").exists():
                ptype = "native-android"
            projects.append({
                "path": f"{cat}/{d.name}",
                "name": d.name,
                "category": cat,
                "type": ptype,
            })
    return projects


def latest_runs(limit=10):
    repo = gh_repo()
    if not repo:
        return {"ok": False, "error": "origin remote is not a GitHub URL"}
    r = run(["gh", "run", "list", "--repo", repo, "--limit", str(limit),
             "--json", "databaseId,number,status,conclusion,workflowName,displayTitle,createdAt,url"])
    if not r["ok"]:
        return {"ok": False, "error": r["err"] or r["out"]}
    try:
        return {"ok": True, "repo": repo, "runs": json.loads(r["out"])}
    except Exception as e:
        return {"ok": False, "error": f"bad JSON: {e}", "raw": r["out"]}


def artifacts_for(run_id):
    repo = gh_repo()
    if not repo:
        return {"ok": False, "error": "origin remote is not a GitHub URL"}
    r = run(["gh", "api", f"repos/{repo}/actions/runs/{run_id}/artifacts",
             "--jq", ".artifacts[] | {name,size_in_bytes,expired,archive_download_url,html_url}"])
    if not r["ok"]:
        return {"ok": False, "error": r["err"] or r["out"], "empty": not r["out"].strip()}
    text = r["out"].strip()
    if not text:
        return {"ok": True, "artifacts": []}
    try:
        dec = json.JSONDecoder()
        items, idx = [], 0
        while idx < len(text):
            while idx < len(text) and text[idx].isspace():
                idx += 1
            if idx >= len(text):
                break
            obj, idx = dec.raw_decode(text, idx)
            items.append(obj)
        return {"ok": True, "artifacts": items}
    except Exception as e:
        return {"ok": False, "error": f"bad JSON: {e}", "raw": text}


def trigger_build(data):
    project = str(data.get("project_path", "")).strip()
    build_type = str(data.get("build_type", "debug")).strip()
    module = str(data.get("module", "")).strip()
    build_task = str(data.get("build_task", "")).strip()
    if not project:
        return {"ok": False, "error": "project_path required"}
    p = Path(project)
    if p.is_absolute() or ".." in p.parts:
        return {"ok": False, "error": "invalid project_path"}
    if not (WORKSPACE / p).is_dir():
        return {"ok": False, "error": f"project not found: {project}"}
    if build_type not in ("debug", "release"):
        return {"ok": False, "error": "build_type must be debug or release"}
    repo = gh_repo()
    if not repo:
        return {"ok": False, "error": "origin remote is not a GitHub URL"}
    cmd = ["gh", "workflow", "run", WORKFLOW, "--repo", repo, "--ref", "master",
           "-f", f"project_path={project}", "-f", f"build_type={build_type}"]
    if module:
        cmd += ["-f", f"module={module}"]
    if build_task:
        cmd += ["-f", f"build_task={build_task}"]
    r = run(cmd, timeout=120)
    if not r["ok"]:
        return {"ok": False, "error": r["err"] or r["out"]}
    return {"ok": True, "repo": repo, "message": r["out"] or "Workflow triggered"}


def import_zip(data):
    zip_path = str(data.get("zip_path", "")).strip()
    category = str(data.get("category", "Apps")).strip()
    name = str(data.get("name", "")).strip()
    overwrite = bool(data.get("overwrite", False))
    if not zip_path or not Path(zip_path).is_file():
        return {"ok": False, "error": "ZIP file not found"}
    if category not in CATEGORIES:
        return {"ok": False, "error": f"category must be one of {', '.join(CATEGORIES)}"}
    cmd = ["bash", str(WORKSPACE / "Shared/scripts/import_zip.sh"), zip_path, category]
    if name:
        cmd.append(name)
    env = os.environ.copy()
    env["OVERWRITE"] = "1" if overwrite else "0"
    try:
        p = subprocess.run(cmd, cwd=str(WORKSPACE), capture_output=True, text=True, timeout=300, env=env)
        return {"ok": p.returncode == 0, "code": p.returncode, "out": p.stdout.strip(), "err": p.stderr.strip()}
    except Exception as e:
        return {"ok": False, "error": str(e)}


class Handler(BaseHTTPRequestHandler):
    def _send(self, status, body, ctype="application/json"):
        data = body if isinstance(body, bytes) else body.encode()
        self.send_response(status)
        self.send_header("Content-Type", ctype)
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _json(self, status, obj):
        self._send(status, json.dumps(obj, indent=2))

    def log_message(self, fmt, *args):
        sys.stderr.write("[dashboard] " + (fmt % args) + "\n")

    def do_GET(self):
        path = self.path.split("?", 1)[0]
        if path in ("/", "/index.html"):
            f = WEB / "index.html"
            if f.is_file():
                self._send(200, f.read_bytes(), "text/html; charset=utf-8")
            else:
                self._send(404, "index.html not found", "text/plain")
            return
        if path == "/api/projects":
            self._json(200, {"ok": True, "workspace": str(WORKSPACE), "projects": list_projects()})
            return
        if path == "/api/runs":
            self._json(200, latest_runs())
            return
        if path.startswith("/api/artifacts/"):
            rid = path.rsplit("/", 1)[-1]
            if not rid.isdigit():
                self._json(400, {"ok": False, "error": "invalid run id"})
                return
            self._json(200, artifacts_for(rid))
            return
        self._json(404, {"ok": False, "error": "not found"})

    def do_POST(self):
        path = self.path.split("?", 1)[0]
        length = int(self.headers.get("Content-Length", "0") or "0")
        raw = self.rfile.read(length) if length else b"{}"
        try:
            data = json.loads(raw.decode() or "{}")
        except Exception:
            self._json(400, {"ok": False, "error": "invalid JSON"})
            return
        if path == "/api/build":
            self._json(200, trigger_build(data))
            return
        if path == "/api/import-zip":
            self._json(200, import_zip(data))
            return
        self._json(404, {"ok": False, "error": "not found"})


if __name__ == "__main__":
    print(f"Workspace: {WORKSPACE}")
    print(f"Dashboard: http://{HOST}:{PORT}")
    print("Uses gh CLI auth. No token stored by this app.")
    ThreadingHTTPServer((HOST, PORT), Handler).serve_forever()
