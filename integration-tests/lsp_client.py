"""A minimal JSON-RPC/LSP client over a subprocess's stdio (stdlib only)."""

import json
import os
import select
import signal
import subprocess
import sys
import tempfile
import time


class ProtocolError(Exception):
    pass


class LspClient:
    def __init__(self, launcher, workspace, env, timeout, samples):
        self.timeout = timeout
        self.samples = samples
        self.buffer = bytearray()
        self.body_size = None
        self.next_id = 0
        self.pending = {}
        self.responses = {}
        self.notifications = []
        self.stderr = tempfile.TemporaryFile()
        self.started = time.monotonic()
        try:
            self.process = subprocess.Popen(
                [str(launcher)], cwd=workspace, env=env, stdin=subprocess.PIPE,
                stdout=subprocess.PIPE, stderr=self.stderr, start_new_session=True,
            )
        except BaseException:
            self.stderr.close()
            raise
        for pipe in (self.process.stdin, self.process.stdout):
            os.set_blocking(pipe.fileno(), False)

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, traceback):
        try:
            if exc_type is not None or self.process.poll() is None:
                try:
                    os.killpg(self.process.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                self.process.wait(timeout=self.timeout)
            if exc_type is not None:
                size = self.stderr.seek(0, os.SEEK_END)
                self.stderr.seek(max(0, size - 8192))
                tail = self.stderr.read(8192).decode("utf-8", errors="replace").strip()
                if tail:
                    print(f"Server stderr (tail):\n{tail}", file=sys.stderr)
        finally:
            self.process.stdin.close()
            self.process.stdout.close()
            self.stderr.close()

    def deadline(self):
        return time.monotonic() + self.timeout

    @staticmethod
    def _frame(message):
        body = json.dumps({"jsonrpc": "2.0", **message}, ensure_ascii=False).encode("utf-8")
        return f"Content-Length: {len(body)}\r\n\r\n".encode("ascii") + body

    def _send(self, *messages):
        data = memoryview(b"".join(self._frame(message) for message in messages))
        deadline = self.deadline()
        fd = self.process.stdin.fileno()
        while data:
            remaining = deadline - time.monotonic()
            if remaining <= 0 or not select.select([], [fd], [], remaining)[1]:
                raise ProtocolError("timed out writing to server stdin")
            try:
                data = data[os.write(fd, data):]
            except BlockingIOError:
                continue
            except BrokenPipeError as exc:
                raise ProtocolError("server closed stdin") from exc

    def notify(self, method, params=None):
        message = {"method": method}
        if params is not None:
            message["params"] = params
        self._send(message)

    def _request(self, method, params):
        self.next_id += 1
        self.pending[self.next_id] = (method, time.monotonic())
        message = {"id": self.next_id, "method": method}
        if params is not None:
            message["params"] = params
        return message

    def request(self, method, params=None):
        message = self._request(method, params)
        self._send(message)
        response = self._response(message["id"], method)
        if "error" in response:
            raise ProtocolError(f"{method}: {response['error']!r}")
        return response["result"]

    def cancel_request(self, method, params):
        message = self._request(method, params)
        request_id = message["id"]
        self._send(message, {"method": "$/cancelRequest", "params": {"id": request_id}})
        return self._response(request_id, f"{method} after cancel")

    def _message(self, deadline):
        fd = self.process.stdout.fileno()
        while time.monotonic() < deadline:
            if self.body_size is None:
                boundary = self.buffer.find(b"\r\n\r\n")
                if boundary > 8192 or (boundary < 0 and len(self.buffer) > 8192):
                    raise ProtocolError("oversized LSP header or non-protocol stdout")
                if boundary >= 0:
                    header = bytes(self.buffer[:boundary])
                    del self.buffer[:boundary + 4]
                    try:
                        fields = dict(line.split(b":", 1) for line in header.lower().split(b"\r\n"))
                        self.body_size = int(fields[b"content-length"])
                        if not 0 < self.body_size <= 32 * 1024 * 1024:
                            raise ValueError("invalid message length")
                    except (KeyError, ValueError) as exc:
                        raise ProtocolError(f"invalid LSP header: {header[:200]!r}") from exc
            if self.body_size is not None and len(self.buffer) >= self.body_size:
                body = bytes(self.buffer[:self.body_size])
                del self.buffer[:self.body_size]
                self.body_size = None
                try:
                    message = json.loads(body.decode("utf-8"))
                except (UnicodeDecodeError, ValueError) as exc:
                    raise ProtocolError(f"invalid LSP JSON: {body[:200]!r}") from exc
                if not isinstance(message, dict) or message.get("jsonrpc") != "2.0":
                    raise ProtocolError(f"invalid JSON-RPC message: {message!r}")
                return message
            remaining = deadline - time.monotonic()
            if remaining <= 0 or not select.select([fd], [], [], remaining)[0]:
                break
            try:
                chunk = os.read(fd, 65536)
            except BlockingIOError:
                continue
            if not chunk:
                raise ProtocolError(f"unexpected server stdout EOF (exit={self.process.poll()})")
            self.buffer.extend(chunk)
        return None

    def _poll(self, deadline):
        message = self._message(deadline)
        if message is None:
            return False
        if "method" in message:
            if "id" in message:
                self._send({"id": message["id"], "error": {
                    "code": -32601, "message": "Client method not supported",
                }})
            else:
                self.notifications.append(message)
        else:
            request_id = message.get("id")
            if request_id not in self.pending or ("result" in message) == ("error" in message):
                raise ProtocolError(f"invalid or unexpected response: {message!r}")
            method, started = self.pending.pop(request_id)
            self.responses[request_id] = message
            outcome = "ok" if "result" in message else message["error"]["code"]
            self.record(method, started, outcome)
        return True

    def record(self, operation, started, outcome="ok"):
        self.samples.append({
            "operation": operation, "ms": round((time.monotonic() - started) * 1000, 3),
            "outcome": outcome,
        })

    def _response(self, request_id, description):
        deadline = self.deadline()
        while request_id not in self.responses:
            if not self._poll(deadline):
                raise ProtocolError(f"timed out waiting for {description} (id={request_id})")
        return self.responses.pop(request_id)

    def wait_notification(self, method, start, predicate, description):
        deadline = self.deadline()
        cursor = start
        while True:
            while cursor < len(self.notifications):
                message = self.notifications[cursor]
                cursor += 1
                if message["method"] == method and predicate(message["params"]):
                    return cursor - 1, message["params"]
            if not self._poll(deadline):
                raise TimeoutError(f"timed out waiting for {description}")

    def observe(self, seconds):
        deadline = time.monotonic() + seconds
        while self._poll(deadline):
            pass

    def shutdown(self):
        if self.request("shutdown") is not None:
            raise ProtocolError("shutdown must return null")
        self.notify("exit")
        try:
            code = self.process.wait(timeout=self.timeout)
        except subprocess.TimeoutExpired as exc:
            raise ProtocolError("server did not exit after shutdown/exit") from exc
        if code != 0:
            raise ProtocolError(f"server exited with status {code} after shutdown/exit")
