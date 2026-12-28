import json
import tempfile
import unittest
from pathlib import Path

from aira.assistant import Assistant
from aira.config import Settings
from aira.providers.openai_responses import OpenAIResponsesProvider
from aira.secrets import CredentialSecretStore
from aira.store import Store


class Response:
    status = 200

    def read(self):
        return json.dumps({"output": [{"type": "message", "content": [{"type": "output_text", "text": "answer"}]}]}).encode()

    def close(self):
        pass


class Connection:
    def __init__(self, host, timeout):
        self.host = host
        self.timeout = timeout
        self.request_args = None

    def request(self, *args, **kwargs):
        self.request_args = (args, kwargs)

    def getresponse(self):
        return Response()

    def close(self):
        pass


class CloudProviderTests(unittest.TestCase):
    def test_responses_provider_uses_fixed_https_endpoint_and_extracts_output(self):
        made = []

        def factory(host, timeout):
            item = Connection(host, timeout)
            made.append(item)
            return item

        provider = OpenAIResponsesProvider("secret-key", "selected-model", connection_factory=factory)
        answer = provider.complete({"content": "hello", "purpose": "answer request"})
        args, kwargs = made[0].request_args
        self.assertEqual(made[0].host, "api.openai.com")
        self.assertEqual(args[0:2], ("POST", "/v1/responses"))
        self.assertEqual(answer, "answer")
        self.assertNotIn("secret-key", kwargs["body"].decode())
        self.assertEqual(kwargs["headers"]["Authorization"], "Bearer secret-key")

    def test_secret_store_round_trips_without_json_settings(self):
        class Backend:
            def __init__(self):
                self.data = {}

            def set_password(self, service, username, secret):
                self.data[(service, username)] = secret

            def get_password(self, service, username):
                return self.data.get((service, username))

            def delete_password(self, service, username):
                self.data.pop((service, username), None)

        backend = Backend()
        store = CredentialSecretStore(backend=backend)
        store.set("openai", "secret")
        self.assertEqual(store.get("openai"), "secret")
        self.assertEqual(set(backend.data), {("AIRA", "openai")})
        store.delete("openai")
        self.assertIsNone(store.get("openai"))

    def test_assistant_denial_does_not_call_provider(self):
        class Provider:
            provider_id = "Test provider"

            def __init__(self):
                self.calls = []

            def complete(self, payload):
                self.calls.append(payload)
                return "answer"

        with tempfile.TemporaryDirectory() as folder:
            store = Store(Path(folder) / "db.sqlite3")
            assistant = Assistant(Settings(), store)
            provider = Provider()
            assistant.cloud_provider = provider
            answer = assistant.ask("ask cloud explain this", cloud_consent=lambda *_: False)
            self.assertEqual(provider.calls, [])
            self.assertIn("No cloud request was sent", answer)
            store.close()


if __name__ == "__main__":
    unittest.main()
