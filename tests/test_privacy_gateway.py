import unittest

from aira.privacy.gateway import CloudRequest, PrivacyGateway


class Provider:
    provider_id = "test-provider"

    def __init__(self):
        self.calls = []

    def complete(self, payload):
        self.calls.append(payload)
        return "ok"


class PrivacyGatewayTests(unittest.TestCase):
    def test_denial_sends_no_provider_request(self):
        provider = Provider()
        request = CloudRequest("Summarize", "private prompt", ("user text",))
        with self.assertRaises(PermissionError):
            PrivacyGateway().submit(request, provider, approve=lambda *_: False)
        self.assertEqual(provider.calls, [])

    def test_approval_sees_provider_and_data_categories(self):
        provider = Provider()
        seen = []
        request = CloudRequest("Research", "question", ("user text", "document excerpt"))
        response = PrivacyGateway().submit(request, provider, approve=lambda p, r: seen.append((p, r)) or True)
        self.assertEqual(response, "ok")
        self.assertEqual(seen[0][0], "test-provider")
        self.assertEqual(seen[0][1].data_categories, ("user text", "document excerpt"))

    def test_secrets_are_redacted_before_prompt_and_provider_call(self):
        provider = Provider()
        request = CloudRequest("Help", "My api_key=abc123 is failing", ("user text",))
        captured = []
        PrivacyGateway().submit(request, provider, approve=lambda _p, safe: captured.append(safe) or True)
        self.assertNotIn("abc123", captured[0].content)
        self.assertNotIn("abc123", provider.calls[0]["content"])

    def test_redacts_json_quoted_secrets_modern_tokens_basic_auth_uris_and_pgp(self):
        sample = (
            '{"api_key": "MySecret123", "password": "ProdPassword!"} '
            "gsk_1234567890abcdefghijklmnop "
            "xai-1234567890abcdefghijklmnop "
            "AQ.Ab8RN6LIPzby7nL7TJ0riYuCv6DXgp16 "
            "github_pat_11AAAAAA0123456789abcdefghij "
            "Authorization: Basic dXNlcjpwYXNz "
            "postgres://alice:DbSecret99@db.local/prod "
            "-----BEGIN PGP PRIVATE KEY BLOCK-----\nabc\n-----END PGP PRIVATE KEY BLOCK-----"
        )
        redacted = PrivacyGateway.redact(sample)
        for leak in (
            "MySecret123",
            "ProdPassword!",
            "gsk_1234567890abcdefghijklmnop",
            "xai-1234567890abcdefghijklmnop",
            "AQ.Ab8RN6LIPzby7nL7TJ0riYuCv6DXgp16",
            "github_pat_11AAAAAA0123456789abcdefghij",
            "dXNlcjpwYXNz",
            "DbSecret99",
            "BEGIN PGP PRIVATE KEY BLOCK",
        ):
            self.assertNotIn(leak, redacted)


if __name__ == "__main__":
    unittest.main()
