#!/usr/bin/env python3
"""Make an isolated mock copy for an explicitly selected localhost port.

Only localhost background URLs are rewritten. Real mod hashes and versions
remain pinned exactly as published in the source mock manifest.
"""

import json
import argparse
import functools
import http.server
import os
import pathlib
import shutil
import signal
import subprocess
import sys
import tempfile
import threading

ROOT = pathlib.Path(__file__).resolve().parent.parent


def prepare(port: int, output: pathlib.Path) -> None:
    if port < 1024 or port > 65535:
        raise SystemExit("PORT must be in 1024..65535")
    output = output.resolve()
    source = (ROOT / "mock").resolve()
    if output == source or source in output.parents or output in source.parents:
        raise SystemExit("Mock destination must be outside the source folder")
    output.mkdir(parents=True, exist_ok=True)
    if any(output.iterdir()):
        raise SystemExit("Mock destination must be empty")
    shutil.copytree(source, output, dirs_exist_ok=True)
    for path in [output / "manifest.json", *(output / "fixtures").glob("*.json")]:
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except json.JSONDecodeError:
            continue  # Intentionally malformed error fixture
        try:
            background = data["appearance"]["background"]
        except (KeyError, TypeError):
            continue
        if background["url"] != "http://127.0.0.1:8765/assets/bg.webp":
            raise SystemExit(f"Unexpected mock background URL in {path.name}")
        # Preserve exact bytes at default port and deterministic line endings
        # on other platforms, including same-revision fingerprint checks.
        if port != 8765:
            path.write_bytes(path.read_bytes().replace(
                b"http://127.0.0.1:8765/assets/bg.webp",
                f"http://127.0.0.1:{port}/assets/bg.webp".encode("ascii")))
    print(f"Prepared isolated Luminants localhost mock on port {port}")


def serve(port: int, fixture: str, serve_only: bool) -> int:
    if not 1024 <= port <= 65535:
        raise SystemExit("PORT must be in 1024..65535")
    with tempfile.TemporaryDirectory(prefix="luminants-mock-") as temporary:
        root = pathlib.Path(temporary)
        prepare(port, root)
        # Generate extra scenario files only in the isolated server tree.
        from generate_fixtures import generate
        generate(root / "manifest.json", root / "fixtures")
        allowed = {"manifest.json", *(f"fixtures/{p.name}" for p in (root / "fixtures").glob("*.json") if not p.name.endswith("-plan.json"))}
        if fixture not in allowed:
            raise SystemExit("Unknown mock manifest fixture")
        handler = functools.partial(http.server.SimpleHTTPRequestHandler, directory=str(root))
        try:
            server = http.server.ThreadingHTTPServer(("127.0.0.1", port), handler)
        except OSError:
            raise SystemExit(f"Cannot bind localhost port {port}; choose another LUMINANTS_MOCK_PORT") from None
        with server:
            url = f"http://127.0.0.1:{port}/{fixture}"
            print(f"LUMINANTS_DATA={url}", flush=True)
            if serve_only:
                if os.name != "nt":
                    def stop(_signum, _frame):
                        raise KeyboardInterrupt
                    signal.signal(signal.SIGTERM, stop)
                try:
                    server.serve_forever()
                except KeyboardInterrupt:
                    pass
                return 0
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                # Do not propagate obsolete launcher account configuration
                # from the parent shell into the development build.
                env = {
                    name: value for name, value in os.environ.items()
                    if not name.upper().startswith(("LUMINANTS_MICROSOFT_", "LUMINANTS_XBOX_"))
                }
                env["LUMINANTS_DATA"] = url
                # pnpm.cmd needs the Windows command interpreter; arguments
                # below are fixed, not derived from user input.
                command = ["cmd.exe", "/d", "/c", "pnpm", "tauri", "dev"] if os.name == "nt" else ["pnpm", "tauri", "dev"]
                return subprocess.call(command, cwd=ROOT, env=env)
            except KeyboardInterrupt:
                return 130
            finally:
                server.shutdown()
                thread.join()


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("port", type=int)
    parser.add_argument("output", nargs="?", type=pathlib.Path)
    parser.add_argument("--serve", action="store_true")
    parser.add_argument("--serve-only", action="store_true")
    parser.add_argument("--fixture", default="manifest.json")
    args = parser.parse_args()
    if args.serve or args.serve_only:
        if args.output is not None:
            parser.error("output is not supported in server mode")
        raise SystemExit(serve(args.port, args.fixture, args.serve_only))
    if args.output is None:
        parser.error("output directory is required")
    prepare(args.port, args.output)


if __name__ == "__main__":
    main()
