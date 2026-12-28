import io
import json
import tempfile
import threading
import unittest
import urllib.request
import urllib.error
from pathlib import Path
from unittest.mock import Mock, patch
from receiver import DeadlineReader, Inbox, PagingServer, handler


class RequestLimitTests(unittest.TestCase):
    def test_deadline_applies_during_buffered_header_and_body_reads(self):
        for read in (lambda stream: stream.readline(), lambda stream: stream.read(4)):
            with self.subTest(read=read):
                connection = Mock()
                connection.gettimeout.return_value = 5.0

                def receive_byte(buffer):
                    buffer[0] = ord("x")
                    return 1

                connection.recv_into.side_effect = receive_byte
                with patch("receiver.time.monotonic", side_effect=[10.0, 11.0, 14.0, 15.0]):
                    with io.BufferedReader(DeadlineReader(connection, 5.0)) as stream:
                        with self.assertRaises(TimeoutError):
                            read(stream)
                self.assertEqual(connection.recv_into.call_count, 2)
                self.assertEqual([call.args[0] for call in connection.settimeout.call_args_list],
                                 [4.0, 5.0, 1.0, 5.0])

    def test_overload_closes_connection_without_starting_a_handler(self):
        class SingleSlotServer(PagingServer):
            max_handlers = 1

        server = SingleSlotServer(("127.0.0.1", 0), Mock(), bind_and_activate=False)
        self.addCleanup(server.server_close)
        first, excess, next_request = Mock(), Mock(), Mock()
        address = ("127.0.0.1", 12345)
        with patch("receiver.ThreadingHTTPServer.process_request") as start:
            server.process_request(first, address)
            server.process_request(excess, address)
            start.assert_called_once_with(first, address)
            excess.close.assert_called_once_with()
            server.process_request_thread(first, address)
            server.process_request(next_request, address)
            self.assertEqual(start.call_count, 2)
            start.assert_called_with(next_request, address)

    def test_short_body_is_rejected_even_if_the_received_bytes_are_valid_json(self):
        inbox = Mock()
        handler_class = handler(inbox)
        request = object.__new__(handler_class)
        request.path = "/slack"
        request.headers = {"Content-Length": "20"}
        request.rfile = io.BytesIO(b'{"text":"valid"}')
        request.respond = Mock()
        request.do_POST()
        self.assertEqual(request.respond.call_args.args[0], 400)
        inbox.receive.assert_not_called()


class InboxTests(unittest.TestCase):
    def test_real_http_protocols_retry_dedup_and_restart(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "inbox.sqlite"
            inbox = Inbox(path)
            server = PagingServer(("127.0.0.1", 0), handler(inbox))
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            def post(route, data):
                request = urllib.request.Request("http://127.0.0.1:" + str(server.server_port) + route,
                    data=json.dumps(data).encode(), headers={"Content-Type": "application/json"})
                try:
                    response = urllib.request.urlopen(request)
                except urllib.error.HTTPError as error:
                    response = error
                with response:
                    return response.status, response.read()
            try:
                payload = {"routing_key": "local-demo-route", "event_action": "trigger", "dedup_key": "incident-1",
                           "payload": {"summary": "Service down", "source": "demo-a", "severity": "critical"}}
                self.assertEqual(post("/fail-next", {"kind": "pagerduty", "count": 1})[0], 200)
                self.assertEqual(post("/pagerduty", payload)[0], 503)
                self.assertEqual(post("/pagerduty", payload)[0], 202)
                self.assertEqual(post("/pagerduty", payload)[0], 202)
                self.assertEqual(post("/slack", {"text": "", "channel": "#local-demo",
                    "attachments": [{"title": "ServiceDown", "text": "STATUS=firing ALERT=ServiceDown"}]})[0], 200)
                self.assertEqual(len(inbox.snapshot()["events"]), 2)
                self.assertEqual(inbox.snapshot()["failedAttempts"], {"pagerduty": 1})
                payload["event_action"] = "resolve"
                self.assertEqual(post("/pagerduty", payload)[0], 202)
                restored = Inbox(path)
                self.assertEqual(len(restored.snapshot()["events"]), 3)
                self.assertEqual(post("/pagerduty", {"routing_key": "real-key"})[0], 400)
                self.assertEqual(post("/slack", {"text": 5})[0], 400)
                self.assertEqual(post("/slack", {"text": "x" * 262144})[0], 413)
            finally:
                server.shutdown(); server.server_close(); thread.join()


if __name__ == "__main__":
    unittest.main()
