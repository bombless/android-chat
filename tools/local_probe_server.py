#!/usr/bin/env python3
import argparse
import json
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


def now() -> str:
    return datetime.now().strftime("%Y-%m-%d %H:%M:%S")


class ProbeHandler(BaseHTTPRequestHandler):
    server_version = "OpenClawProbe/1.0"

    def do_POST(self) -> None:
        content_length = int(self.headers.get("Content-Length", "0"))
        raw = self.rfile.read(content_length) if content_length > 0 else b""
        text = raw.decode("utf-8", errors="replace")

        print(f"\n[{now()}] ===== Incoming Request =====", flush=True)
        print(f"[{now()}] {self.command} {self.path}", flush=True)
        print(f"[{now()}] Content-Type: {self.headers.get('Content-Type', '')}", flush=True)
        print(f"[{now()}] Content-Length: {content_length}", flush=True)
        for key, value in self.headers.items():
            print(f"[{now()}] Header {key}: {value}", flush=True)
        print(f"[{now()}] Body:\n{text}", flush=True)

        parsed = None
        try:
            parsed = json.loads(text) if text.strip() else {}
        except json.JSONDecodeError:
            parsed = {"_raw": text}

        reply_text = (
            "local probe ok; "
            f"content_type={self.headers.get('Content-Type', '')}; "
            f"path={self.path}"
        )
        response = {
            "id": "chatcmpl-local-probe",
            "object": "chat.completion",
            "created": int(datetime.now().timestamp()),
            "model": (parsed.get("model") if isinstance(parsed, dict) else "probe-model") or "probe-model",
            "choices": [
                {
                    "index": 0,
                    "message": {
                        "role": "assistant",
                        "content": reply_text,
                    },
                    "finish_reason": "stop",
                }
            ],
            "usage": {
                "prompt_tokens": 1,
                "completion_tokens": 1,
                "total_tokens": 2,
            },
        }

        payload = json.dumps(response, ensure_ascii=False).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, format: str, *args) -> None:
        return


def main() -> None:
    parser = argparse.ArgumentParser(description="Local HTTP probe server for Android request inspection")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", default=18080, type=int)
    args = parser.parse_args()

    server = ThreadingHTTPServer((args.host, args.port), ProbeHandler)
    print(f"[{now()}] Listening on http://{args.host}:{args.port}", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        print(f"[{now()}] Shutting down.", flush=True)
        server.server_close()


if __name__ == "__main__":
    main()
