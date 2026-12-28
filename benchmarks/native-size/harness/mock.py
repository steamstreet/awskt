"""A mock Lambda Runtime API and mock AWS services, on one port, with timestamps.

Paths under /2018-06-01/ are the Runtime API; everything else is AWS. A run is a series of
invocations for one started process:

  POST /control/start?n=N    begin a run of N invocations, forgetting the previous one
  GET  /control/result       the run's timestamps, and what was wrong with its responses

Times are CLOCK_MONOTONIC nanoseconds. Containers on one host share that clock, so the runner's
process start time and these can be subtracted.
"""
import json
import re
import ssl
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

now = time.monotonic_ns


class Run:
    def __init__(self, count):
        self.count = count
        self.next_at = []      # when each GET /invocation/next arrived
        self.sent_at = []      # when each event was sent
        self.response_at = []  # when each response arrived
        self.aws = []          # which AWS operations were called
        self.problems = []
        self.done = threading.Event()
        self.over = threading.Event()


run = Run(0)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    # Send each response at once instead of waiting for the client's delayed ACK.
    disable_nagle_algorithm = True
    wbufsize = -1

    def log_message(self, *args):
        pass

    def read_body(self):
        if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
            body = b""
            while True:
                size = int(self.rfile.readline().split(b";")[0], 16)
                if size == 0:
                    while self.rfile.readline() not in (b"\r\n", b""):
                        pass
                    return body
                body += self.rfile.read(size)
                self.rfile.readline()
        return self.rfile.read(int(self.headers.get("Content-Length") or 0))

    def reply(self, status, body, content_type="application/json", **headers):
        if not isinstance(body, bytes):
            body = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        for name, value in headers.items():
            self.send_header(name.replace("_", "-"), value)
        self.end_headers()
        self.wfile.write(body)
        self.wfile.flush()

    def do_GET(self):
        global run
        arrived = now()
        if self.path.endswith("/runtime/invocation/next"):
            r = run
            i = len(r.next_at)
            r.next_at.append(arrived)
            if i >= r.count:
                # Hold the poll, as Lambda does for an idle function, until the run is over.
                r.done.set()
                r.over.wait(120)
                self.close_connection = True
                return
            r.sent_at.append(now())
            self.reply(200, {"id": f"item-{i}"},
                       Lambda_Runtime_Aws_Request_Id=f"req-{i}",
                       Lambda_Runtime_Deadline_Ms=str(int(time.time() * 1000) + 30000),
                       Lambda_Runtime_Invoked_Function_Arn="arn:aws:lambda:us-west-2:000000000000:function:bench",
                       Lambda_Runtime_Trace_Id="Root=1-00000000-000000000000000000000000;Sampled=0")
        elif self.path == "/control/result":
            r = run
            # The idle poll stays held until the next run starts, so that the process is still
            # there when the runner reads its peak memory.
            r.done.wait(60)
            self.reply(200, {k: getattr(r, k) for k in ("count", "next_at", "sent_at", "response_at", "aws", "problems")})
        elif self.path.startswith("/bench-bucket/item-"):
            run.aws.append("GetObject")
            key = self.path.split("?")[0].split("/")[-1]
            self.reply(200, f"object-of-{key}".encode(), "text/plain", ETag='"0"',
                       Last_Modified="Wed, 01 Jan 2025 00:00:00 GMT")
        else:
            run.problems.append(f"unexpected GET {self.path}")
            self.reply(404, {})

    def do_POST(self):
        global run
        arrived = now()
        body = self.read_body()
        if self.path.startswith("/control/start"):
            run.over.set()
            run = Run(int(self.path.split("n=")[1]))
            return self.reply(200, {})
        response = re.search(r"/runtime/invocation/req-(\d+)/response$", self.path)
        if response:
            run.response_at.append(arrived)
            i = response[1]
            got = json.loads(body)
            services = set(run.aws)
            want = {"value": f"value-of-item-{i}"}
            if "GetObject" in services:
                want.update({"object": f"object-of-item-{i}", "eventId": "event-1"})
            if got != want:
                run.problems.append(f"response {i}: {got}")
            return self.reply(202, {})
        if "/runtime/" in self.path:
            run.problems.append(f"{self.path}: {body.decode(errors='replace')[:600]}")
            return self.reply(202, {})
        target = self.headers.get("X-Amz-Target", "")
        if not self.headers.get("Authorization", "").startswith("AWS4-HMAC-SHA256"):
            run.problems.append(f"unsigned {target}")
        if target == "DynamoDB_20120810.GetItem":
            run.aws.append("GetItem")
            pk = json.loads(body)["Key"]["pk"]["S"]
            return self.reply(200, {"Item": {"pk": {"S": pk}, "value": {"S": f"value-of-{pk}"}, "n": {"N": "1"}}},
                              "application/x-amz-json-1.0", x_amzn_RequestId="r")
        if target == "AWSEvents.PutEvents":
            run.aws.append("PutEvents")
            return self.reply(200, {"FailedEntryCount": 0, "Entries": [{"EventId": "event-1"}]},
                              "application/x-amz-json-1.1", x_amzn_RequestId="r")
        run.problems.append(f"unexpected POST {self.path} {target} {dict(self.headers)} {body[:200]}")
        self.reply(400, {})


class Server(ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 128
    tls = None

    def finish_request(self, request, client_address):
        # On the connection's own thread, so that a handshake never blocks accept().
        if self.tls:
            request = self.tls.wrap_socket(request, server_side=True)
        super().finish_request(request, client_address)


if len(sys.argv) > 2:
    # The same services over HTTPS on a second port, with a certificate from the benchmark's own CA.
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(sys.argv[3], sys.argv[4])
    secure = Server(("", int(sys.argv[2])), Handler)
    secure.tls = context
    threading.Thread(target=secure.serve_forever, daemon=True).start()
Server(("", int(sys.argv[1])), Handler).serve_forever()
