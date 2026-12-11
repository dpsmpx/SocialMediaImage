import io
import json
import ssl
import unittest
from unittest.mock import patch
from urllib.parse import parse_qs

from tools.cs.mobile import beget


class BegetTest(unittest.TestCase):
    def test_api_sends_password_in_post_body_and_does_not_follow_redirects(self):
        body = {'status': 'success', 'answer': {'status': 'success', 'result': []}}
        with patch.object(beget, 'build_opener') as opener:
            opener.return_value.open.return_value = io.BytesIO(json.dumps(body).encode())
            self.assertEqual(beget.api_list('site/getList', 'test login', 'p&+=#'), [])
            request = opener.return_value.open.call_args.args[0]
            self.assertIsInstance(opener.call_args.args[0], beget.NoRedirect)
        self.assertEqual(request.full_url, 'https://api.beget.com/api/site/getList')
        self.assertEqual(request.get_method(), 'POST')
        self.assertEqual(parse_qs(request.data.decode()), {
            'login': ['test login'], 'passwd': ['p&+=#'], 'output_format': ['json'],
        })
        with self.assertRaises(ValueError):
            beget.api_list('site/delete', 'test login', 'p&+=#')

    def test_report_contains_only_the_current_domain_and_sanitized_fields(self):
        fixture = [
            [{'path': 'another/public_html', 'domains': [{'fqdn': 'example.org'}]},
             {'path': 'dpsmpx.com/public_html', 'domains': [
                 {'fqdn': 'DPSMPX.COM.', 'ssl': True, 'php_version': '8.2', 'internal_id': 'secret'},
             ]}],
            [{'fqdn': 'example.org', 'date_expire': '2028-01-01'},
             {'fqdn': 'dpsmpx.com', 'registrar_status': 'delegated', 'date_expire': '2028-10-05', 'auto_renew': '0'}],
        ]
        with patch.object(beget, 'api_list', side_effect=fixture):
            result = beget.report({'beget': {'login': 'fixture', 'password': 'synthetic'}})
        self.assertEqual(result, {'domain': {'registration': 'delegated', 'expires': '2028-10-05', 'auto_renew': False},
                                  'site': {'path': 'dpsmpx.com/public_html', 'ssl': True, 'php': '8.2'}})

    def test_api_error_does_not_echo_provider_message(self):
        with patch.object(beget, 'build_opener') as opener:
            opener.return_value.open.return_value = io.BytesIO(json.dumps({
                'status': 'error', 'error_code': 'AUTH_ERROR', 'error_text': 'synthetic-secret',
            }).encode())
            with self.assertRaisesRegex(ValueError, 'Beget отклонил API-доступ') as error:
                beget.api_list('domain/getList', 'fixture', 'synthetic-secret')
        self.assertNotIn('synthetic-secret', str(error.exception))

    def test_public_report_handles_the_old_api_and_invalid_certificates(self):
        for marker in ({}, {'build': {'commit': '0123456789ab', 'built': '2026-12-11T00:00:00Z'}}):
            with patch.object(beget.http.client, 'HTTPSConnection') as factory:
                conn = factory.return_value
                conn.sock.getpeercert.return_value = {'notAfter': 'Jan  1 00:00:00 2027 GMT'}
                response = conn.getresponse.return_value.__enter__.return_value
                response.status = 200
                response.read.return_value = json.dumps(marker).encode()
                result = beget.public_report()
            self.assertEqual(result['http'], 200)
            self.assertEqual(result['tls_expires'], '2027-01-01T00:00:00+00:00')
            self.assertEqual(result['commit'], marker.get('build', {}).get('commit'))

        with patch.object(beget.http.client, 'HTTPSConnection') as factory:
            conn = factory.return_value
            conn.connect.side_effect = ssl.SSLCertVerificationError('invalid cert')
            result = beget.public_report()
            conn.request.assert_not_called()
        self.assertIsNone(result['http'])
        self.assertIn('не прошёл проверку', result['error'])
