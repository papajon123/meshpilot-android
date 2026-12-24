"""Contract for the disposable runner's loopback bootstrap."""
import importlib.util
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch


path = Path(__file__).parent / 'live-acceptance' / 'fixture_service.py'
spec = importlib.util.spec_from_file_location('fixture_service', path)
fixture = importlib.util.module_from_spec(spec)
spec.loader.exec_module(fixture)


class AccessFixtureTest(unittest.TestCase):
    def routes(self, config, pipe=None):
        handler = fixture.live_handler(config, pipe)
        with patch.object(handler, 'dispatch') as dispatch:
            handler.do_GET(handler.__new__(handler))
        return dispatch.call_args.args[0]

    def test_access_does_not_expose_seeds_or_owner(self):
        config = {'liveFixture': {'owner': True}, 'access': {
            'viewer': {}, 'authenticators': {'ordinary': 'first', 'trusted': 'second'},
        }}
        routes = self.routes(config)
        self.assertEqual(set(routes), {('GET', '/' + key) for key in ('access', 'ordinary', 'trusted')})
        self.assertEqual(routes['GET', '/access'](), {'viewer': {}})
        with patch.object(fixture, 'current_code') as generate:
            routes['GET', '/ordinary']()
            generate.assert_called_once_with('first')
            routes['GET', '/trusted']()
            generate.assert_called_with('second')

    def test_ordinary_has_no_access_endpoints(self):
        routes = self.routes({'liveFixture': {'ordinary': True}})
        self.assertEqual(set(routes), {('GET', '/fixture')})
        self.assertEqual(routes['GET', '/fixture'](), {'ordinary': True})

    def test_desktop_signal_before_request_never_exposes_pipe_or_text(self):
        with tempfile.TemporaryDirectory() as root:
            pipe = Path(root) / 'field'
            os.mkfifo(pipe)
            other = Path(root) / 'keys'
            os.mkfifo(other)
            with pipe.open('r+b', buffering=0) as reader, other.open('r+b', buffering=0) as keys:
                with tempfile.TemporaryFile() as request:
                    routes = self.routes({'access': {'authenticators': {}}, 'desktopDir': root},
                                         {'desktop': (request, reader), 'keys': (request, keys)})
                    pipe.write_bytes(b'R')
                    self.assertEqual(routes['GET', '/ready-desktop'](), {'ready': True})
                    request.seek(0)
                    self.assertEqual(request.read(), b'?')
                self.assertEqual(routes['GET', '/access'](), {})
                pipe.write_bytes(b'M')
                self.assertEqual(fixture.wait_for_field(keys, 0), {'matched': False})
                other.write_bytes(b'X')
                self.assertEqual(routes['GET', '/keys'](), {'matched': False})
                self.assertEqual(routes['GET', '/desktop'](), {'matched': True})
