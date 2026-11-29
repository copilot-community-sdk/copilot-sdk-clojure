"""From the checkout: python3 examples/fixtures/optional_smoke.py (cached SDK dependencies)."""

import json
import os
import platform
import shutil
import subprocess
import sys
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Thread


def completion(request):
    assert request["model"] == "probe-deployment"
    tools = {t["function"]["name"] for t in request.get("tools", [])}
    listed = "samples-list_files"
    summary = "summarize_files"
    if listed in tools:
        assert tools in ({listed}, {listed, summary})
        results = [m["content"] for m in request["messages"] if m["role"] == "tool"]
        if not results:
            return tool_call(listed, {})
        assert results[0] == "garden.md\nweather.csv"
        if summary in tools:
            if len(results) == 1:
                return tool_call(summary, {"files": results[0].splitlines()})
            assert results[1:] == ["2 files: garden.md, weather.csv."]
        return {"role": "assistant", "content": results[-1]}, "stop"
    return {"role": "assistant", "content": "2 + 2 is 4."}, "stop"


def tool_call(name, args):
    call = {"index": 0, "id": "call-" + name, "type": "function",
            "function": {"name": name, "arguments": json.dumps(args)}}
    return {"role": "assistant", "tool_calls": [call]}, "tool_calls"


class Model(BaseHTTPRequestHandler):
    def do_POST(self):
        assert self.path == "/v1/chat/completions" and "Authorization" not in self.headers
        request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        delta, finish = self.server.completion(request)
        self.server.requests += 1
        if request.get("stream"):
            chunks = [{"id": "fixture", "object": "chat.completion.chunk", "created": 1,
                       "model": request["model"], "choices": [{"index": 0, "delta": d, "finish_reason": f}]}
                      for d, f in [(delta, None), ({}, finish)]]
            body = ("".join("data: " + json.dumps(c) + "\n\n" for c in chunks) + "data: [DONE]\n\n").encode()
            content_type = "text/event-stream"
        else:
            message = {"role": "assistant", "content": delta.get("content"), **{k: v for k, v in delta.items()
                                                                                   if k == "tool_calls"}}
            body = json.dumps({"id": "fixture", "object": "chat.completion", "created": 1, "model": request["model"],
                               "choices": [{"index": 0, "message": message, "finish_reason": finish}]}).encode()
            content_type = "application/json"
        self.send_response(200)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def run(namespace, completion, expected_requests, expected_output=(), check_no_gh=False):
    classifier = {("Darwin", "arm64"): "native-darwin-arm64",
                  ("Linux", "x86_64"): "native-linux-x64"}[platform.system(), platform.machine()]
    cp = subprocess.check_output(["clojure", "-Spath", "-M:examples:" + classifier], text=True).strip()
    cp = os.pathsep.join(str(Path(p).resolve()) for p in cp.split(os.pathsep))
    java = shutil.which("java")
    work = Path("target/example-work").resolve()
    work.mkdir(exist_ok=True, parents=True)
    with TemporaryDirectory(dir=work) as home, HTTPServer(("127.0.0.1", 0), Model) as model:
        port = model.server_port
        model.completion = completion
        model.requests = 0
        thread = Thread(target=model.serve_forever)
        thread.start()
        try:
            guard = (["/usr/bin/sandbox-exec", "-p", "(version 1)(allow default)(deny network*)"
                      f'(allow network-outbound (remote ip "localhost:{port}"))']
                     if platform.system() == "Darwin" else [])
            env = {"HOME": home, "USERPROFILE": home, "TMPDIR": home, "PATH": os.defpath,
                   "COPILOT_DEMO_BASE_URL": f"http://127.0.0.1:{port}/v1", "COPILOT_DEMO_MODEL": "probe-deployment",
                   "COPILOT_DEMO_PYTHON": sys.executable, "COPILOT_DEMO_OPENAI_KEY": "unused-test-value"}
            if check_no_gh:
                bindir = Path(home) / "bin"
                bindir.mkdir()
                gh = bindir / "gh"
                gh.write_text('#!/bin/sh\nprintf "called\\n" >> "$HOME/gh-calls"\nexit 1\n')
                gh.chmod(0o700)
                env["PATH"] = str(bindir) + os.pathsep + os.defpath
            command = [java, "--enable-native-access=ALL-UNNAMED", "-Dclojure.main.report=stderr",
                       "-Duser.home=" + home, "-Djava.io.tmpdir=" + home, "-cp", cp,
                       "clojure.main", "-m", namespace]
            result = subprocess.run(guard + command, cwd=home, env=env, stdout=subprocess.PIPE,
                                    text=True, timeout=210)
            print(result.stdout, end="")
            result.check_returncode()
            assert model.requests == expected_requests
            for line in expected_output:
                assert line in result.stdout, f"{namespace} did not print {line!r}"
            if check_no_gh:
                assert not (Path(home) / "gh-calls").exists(), "The example invoked GitHub CLI"
        finally:
            model.shutdown()
            thread.join()


if __name__ == "__main__":
    run("fixtures.optional-smoke", completion, 0)
    run("metadata-api", completion, 0, check_no_gh=True)
    run("elicitation-provider", completion, 0, check_no_gh=True)
    run("session-filesystem", completion, 0)
    run("byok-provider", completion, 1, ["Assistant: 2 + 2 is 4."])
    run("mcp-local-server", completion, 2, ["Assistant: garden.md\nweather.csv"])
    run("mcp-local-server-with-custom-tools", completion, 3, ["Assistant: 2 files: garden.md, weather.csv."])
