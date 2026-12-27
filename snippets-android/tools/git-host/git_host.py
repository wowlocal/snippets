#!/usr/bin/env python3
"""A Git host for the Android app's device tests, on this machine's loopback only.

Real bare repositories in a temporary folder, served by the real `git http-backend` and by a
throwaway, unprivileged `sshd`. The device reaches both through `adb reverse`. Everything else is
the tests' remote control, under /control/: make a repository, look into it, break the connection
at a chosen request, replace the SSH host key. `run.sh` starts it; nothing of the user's git or ssh
configuration, agent or keys is read, and nothing is left behind.
"""

import argparse
import base64
import getpass
import http.server
import json
import os
import re
import secrets
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time

GIT = subprocess.run(["/usr/bin/xcrun", "--find", "git"], capture_output=True, text=True).stdout.strip() or shutil.which("git")
EXEC_PATH = subprocess.run([GIT, "--exec-path"], capture_output=True, text=True, check=True).stdout.strip()
SSHD = "/usr/sbin/sshd"
KEYGEN = "/usr/bin/ssh-keygen"

# What a test may ask of git: reading, and the changes another writer could make.
READING = {"rev-parse", "rev-list", "show", "ls-tree", "log", "fsck"}


def environment(home):
    return {
        "HOME": home, "PATH": f"{os.path.dirname(GIT)}:{EXEC_PATH}:/usr/bin:/bin", "GIT_CONFIG_NOSYSTEM": "1",
        "GIT_CONFIG_GLOBAL": "/dev/null", "GIT_TERMINAL_PROMPT": "0",
    }


class Repository:
    def __init__(self, root, name):
        self.name = name
        self.path = os.path.join(root, f"{name}.git")
        self.username = "tester"
        self.token = "test-token-" + secrets.token_hex(8)
        self.home = os.path.join(root, ".home")
        self.log = []
        self.faults = []
        self.lock = threading.Lock()
        os.makedirs(self.home, exist_ok=True)
        self.git("init", "--bare", "--quiet", "--initial-branch=main", self.path)

    def git(self, *arguments, cwd=None):
        command = [GIT, "-c", "user.name=Other", "-c", "user.email=other@example.invalid", "-c", "commit.gpgsign=false", *arguments]
        result = subprocess.run(command, capture_output=True, env=environment(self.home), cwd=cwd or self.home, timeout=60)
        if result.returncode != 0:
            raise RuntimeError(result.stderr.decode(errors="replace"))
        return result.stdout

    def commit(self, branch, files, remove):
        """What another device, or somebody in the browser, commits."""
        work = tempfile.mkdtemp(dir=self.home)
        exists = subprocess.run([GIT, "--git-dir", self.path, "rev-parse", "--verify", "--quiet", f"refs/heads/{branch}"],
                                capture_output=True, env=environment(self.home)).returncode == 0
        if exists:
            self.git("clone", "--quiet", "--branch", branch, self.path, work)
        else:
            self.git("init", "--quiet", f"--initial-branch={branch}", work)
            self.git("remote", "add", "origin", self.path, cwd=work)
        for name, text in files.items():
            os.makedirs(os.path.dirname(os.path.join(work, name)) or work, exist_ok=True)
            with open(os.path.join(work, name), "w", encoding="utf-8") as handle:
                handle.write(text)
        for name in remove:
            os.remove(os.path.join(work, name))
        self.git("add", "-A", cwd=work)
        self.git("commit", "--quiet", "-m", "external edit", cwd=work)
        self.git("push", "--quiet", "origin", f"HEAD:refs/heads/{branch}", cwd=work)
        shutil.rmtree(work)

    def next_fault(self, summary):
        with self.lock:
            for fault in self.faults:
                if fault["match"] in summary:
                    if fault.get("skip", 0) > 0:
                        fault["skip"] -= 1
                        return None
                    fault["times"] -= 1
                    if fault["times"] <= 0:
                        self.faults.remove(fault)
                    return fault
        return None


class Ssh:
    """One sshd per run. A key gets in only through /control/ssh/authorize, and only to run git."""

    def __init__(self, root, port):
        self.directory = os.path.join(root, "ssh")
        self.root = root
        self.port = port
        self.process = None
        self.keys = set()
        os.makedirs(self.directory, mode=0o700)
        self.shell = os.path.join(self.directory, "git-only")
        with open(self.shell, "w", encoding="utf-8") as handle:
            handle.write(f'#!/bin/sh\nexport PATH="{EXEC_PATH}:{os.path.dirname(GIT)}:/usr/bin:/bin"\nexec "{EXEC_PATH}/git-shell" -c "$SSH_ORIGINAL_COMMAND"\n')
        os.chmod(self.shell, 0o700)
        self.new_host_key("ecdsa")

    def new_host_key(self, kind):
        self.stop()
        for name in ("host", "host.pub"):
            path = os.path.join(self.directory, name)
            if os.path.exists(path):
                os.remove(path)
        subprocess.run([KEYGEN, "-q", "-t", kind, "-N", "", "-C", "host", "-f", os.path.join(self.directory, "host")], check=True, env={})
        self.write_keys()
        self.start()

    def write_keys(self):
        with open(os.path.join(self.directory, "authorized_keys"), "w", encoding="utf-8") as handle:
            for key in self.keys:
                handle.write(f'restrict,command="{self.shell}" {key}\n')

    def fingerprint(self):
        output = subprocess.run([KEYGEN, "-lf", os.path.join(self.directory, "host.pub")], capture_output=True, text=True, check=True, env={})
        return output.stdout.split()[1]

    def key_exchanges(self):
        """The key exchange algorithm of every connection so far, as sshd reports it."""
        with open(os.path.join(self.directory, "log"), encoding="utf-8", errors="replace") as log:
            return re.findall(r"kex: algorithm: (\S+)", log.read())

    def start(self):
        configuration = os.path.join(self.directory, "sshd_config")
        with open(configuration, "w", encoding="utf-8") as handle:
            handle.write("\n".join([
                f"Port {self.port}", "ListenAddress 127.0.0.1", f"HostKey {self.directory}/host", f"PidFile {self.directory}/sshd.pid",
                f"AuthorizedKeysFile {self.directory}/authorized_keys", f"AllowUsers {getpass.getuser()}", "PasswordAuthentication no",
                "KbdInteractiveAuthentication no", "UsePAM no", "StrictModes no", "PermitUserRC no", "PermitUserEnvironment no",
                "SetEnv GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null", "LogLevel DEBUG1", ""]))
        with open(os.path.join(self.directory, "log"), "ab") as log:
            self.process = subprocess.Popen([SSHD, "-D", "-e", "-f", configuration], stdout=log, stderr=log, env={"PATH": "/usr/bin:/bin"})
        for _ in range(200):
            if self.process.poll() is not None:
                raise RuntimeError("sshd did not start")
            with socket.socket() as probe:
                if probe.connect_ex(("127.0.0.1", self.port)) == 0:
                    return
            time.sleep(0.025)
        raise RuntimeError("sshd does not answer")

    def stop(self):
        if self.process is None:
            return
        subprocess.run(["/usr/bin/pkill", "-P", str(self.process.pid)], check=False)
        self.process.terminate()
        self.process.wait(timeout=5)
        self.process = None


class Host(http.server.ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, port, ssh_port, root):
        super().__init__(("127.0.0.1", port), Handler)
        self.root = root
        self.repositories = {}
        self.ssh = Ssh(root, ssh_port)


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, format, *args):  # noqa: A002 - the name is http.server's
        pass

    def do_GET(self):
        self.route()

    def do_POST(self):
        self.route()

    def route(self):
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length) if length else b""
        path, _, query = self.path.partition("?")
        if path.startswith("/control/"):
            try:
                answer = self.control(path[len("/control/"):], json.loads(body or b"{}"))
                self.respond(200, {"Content-Type": "application/json"}, json.dumps(answer).encode())
            except Exception as error:  # noqa: BLE001 - reported to the test
                self.respond(500, {"Content-Type": "text/plain"}, repr(error).encode())
            return
        repository = self.server.repositories.get(path.split("/")[1].removesuffix(".git"))
        if repository is None:
            self.respond(404, {}, b"")
            return
        service = query.removeprefix("service=") if query.startswith("service=") else ""
        summary = f"{self.command} {path.rsplit('/', 1)[-1]} {service}".strip()
        repository.log.append(summary)
        fault = repository.next_fault(summary)
        if fault and fault["kind"] == "drop":
            return self.drop()
        if fault and fault["kind"] == "status":
            return self.respond(fault["status"], {}, b"")
        if fault and fault["kind"] == "delay":
            time.sleep(fault["seconds"])
        expected = "Basic " + base64.b64encode(f"{repository.username}:{repository.token}".encode()).decode()
        if self.headers.get("Authorization") != expected:
            self.respond(401, {"WWW-Authenticate": 'Basic realm="test"'}, b"")
            return
        status, headers, answer = self.backend(repository, path, query, body)
        if fault and fault["kind"] == "drop-answer":
            return self.drop()
        self.respond(status, headers, answer)

    def control(self, command, arguments):
        host = self.server
        if command == "ping":
            return {}
        if command == "repository":
            name = secrets.token_hex(6)
            repository = host.repositories[name] = Repository(host.root, name)
            return {
                "name": name, "username": repository.username, "token": repository.token,
                "url": f"http://127.0.0.1:{host.server_address[1]}/{name}.git",
                "ssh": f"ssh://{getpass.getuser()}@127.0.0.1:{host.ssh.port}{repository.path}",
            }
        if command == "ssh/authorize":
            host.ssh.keys = {arguments["key"]} if arguments["key"] else set()
            host.ssh.write_keys()
            return {}
        if command == "ssh/new-host-key":
            host.ssh.new_host_key(arguments.get("type", "ecdsa"))
            return {"fingerprint": host.ssh.fingerprint()}
        if command == "ssh/fingerprint":
            return {"fingerprint": host.ssh.fingerprint()}
        if command == "ssh/key-exchanges":
            return {"algorithms": host.ssh.key_exchanges()}
        repository = host.repositories[arguments["name"]]
        if command == "git":
            if arguments["arguments"][0] not in READING:
                raise ValueError("not a reading command")
            return {"output": repository.git("--git-dir", repository.path, *arguments["arguments"]).decode(errors="replace")}
        if command == "commit":
            repository.commit(arguments["branch"], arguments.get("files", {}), arguments.get("remove", []))
            return {}
        if command == "token":
            repository.token = arguments["token"]
            return {}
        if command == "fault":
            fault = {"times": 1, **arguments}
            with repository.lock:
                repository.faults.append(fault)
            return {}
        if command == "heal":
            with repository.lock:
                repository.faults.clear()
            return {}
        if command == "log":
            answer, repository.log = repository.log, []
            return {"requests": answer}
        raise ValueError(command)

    def drop(self):
        """The connection breaks, as it does between a phone and a host."""
        self.close_connection = True
        self.connection.shutdown(socket.SHUT_RDWR)

    def backend(self, repository, path, query, body):
        variables = {
            **environment(repository.home), "GIT_PROJECT_ROOT": self.server.root, "GIT_HTTP_EXPORT_ALL": "1", "PATH_INFO": path,
            "QUERY_STRING": query, "REQUEST_METHOD": self.command, "REMOTE_USER": repository.username, "REMOTE_ADDR": "127.0.0.1",
            "CONTENT_TYPE": self.headers.get("Content-Type", ""), "CONTENT_LENGTH": str(len(body)),
        }
        output = subprocess.run([GIT, "http-backend"], input=body, capture_output=True, env=variables, timeout=120).stdout
        head, _, answer = output.partition(b"\r\n\r\n")
        status, headers = 200, {}
        for line in head.decode("latin-1").splitlines():
            name, _, value = line.partition(":")
            if name.lower() == "status":
                status = int(value.split()[0])
            else:
                headers[name] = value.strip()
        return status, headers, answer

    def respond(self, status, headers, body):
        self.send_response(status)
        for name, value in headers.items():
            self.send_header(name, value)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=18480)
    parser.add_argument("--ssh-port", type=int, default=18422)
    arguments = parser.parse_args()
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))
    root = os.path.realpath(tempfile.mkdtemp(prefix="snippets-git-host-"))
    host = None
    try:
        host = Host(arguments.port, arguments.ssh_port, root)
        print("READY", flush=True)
        host.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        if host is not None:
            host.ssh.stop()
        shutil.rmtree(root, ignore_errors=True)


if __name__ == "__main__":
    main()
