#!/usr/bin/python3
"""Synthetic gh api: only the fixed bridge command line, against a loopback fixture."""

from contextlib import closing
import http.client
import json
from pathlib import Path
import os
import sys
from urllib.parse import urlsplit


def main():
    prefix = ["api", "--hostname", "github.com", "--include", "--method"]
    headers = ["-H", "Accept: application/vnd.github+json", "-H", "X-GitHub-Api-Version: 2022-11-28",
               "-H", "Cache-Control: no-cache"]
    args = sys.argv[1:]
    assert args[:len(prefix)] == prefix
    method, *tail = args[len(prefix):]
    assert tail[:len(headers)] == headers
    tail = tail[len(headers):]
    body = None
    if method == "POST":
        if tail[:2] == ["--input", "-"]:
            body = json.dumps(json.load(sys.stdin))
        else:
            assert tail[0] == "-f" and tail[1].startswith("content=")
            body = json.dumps({"content": tail[1][len("content="):]})
        tail = tail[2:]
    else:
        assert method == "GET"
    assert len(tail) == 2 and tail[0] == "--" and tail[1].startswith("/")
    assert not tail[1].startswith("//") and "://" not in tail[1]
    assert Path.cwd() == Path("/")
    assert os.environ["GH_PROMPT_DISABLED"] == "1" and os.environ["NO_COLOR"] == "1"
    assert not {"GH_TOKEN", "GITHUB_TOKEN", "GH_ENTERPRISE_TOKEN", "GH_HOST", "GH_CONFIG_DIR", "XDG_CONFIG_HOME",
                "SSH_AUTH_SOCK", "HTTP_PROXY", "HTTPS_PROXY", "PI_CODING_AGENT_DIR"} & os.environ.keys()
    assert sys.stdin.read() == ""
    url = urlsplit(Path(__file__).with_suffix(".url").read_text(encoding="utf-8"))
    assert url.scheme == "http" and url.hostname in ("127.0.0.1", "::1") and url.port is not None
    with closing(http.client.HTTPConnection(url.hostname, url.port, timeout=20)) as as_fixture:
        as_fixture.request(method, tail[1], body=body)
        response = as_fixture.getresponse()
        for item in [f"HTTP/2.0 {response.status} {response.reason}\n", *
                     (f"{name}: {value}\r\n" for name, value in response.getheaders()), "\r\n"]:
            sys.stdout.buffer.write(item.encode("iso-8859-1"))
        while block := response.read(64 * 1024):
            sys.stdout.buffer.write(block)
        if response.status >= 400:
            print("gh: synthetic-private-diagnostic", file=sys.stderr)
        return 0 if response.status < 300 else 1


if __name__ == "__main__":
    sys.exit(main())
