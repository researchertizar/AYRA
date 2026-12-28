import json
import unittest

from aira.providers.chat_completion import (
    CLOUD_MODEL_PRESETS,
    GeminiChatProvider,
    LocalLlamaServer,
    OpenAICompatibleChatProvider,
    looks_like_api_key,
    probe_cloud_connection,
)


class _Response:
    status = 200

    def __init__(self, data):
        self.data = json.dumps(data).encode()

    def read(self):
        return self.data


class _Connection:
    def __init__(self, *args, response=None, **kwargs):
        self.response = response or _Response({"choices": [{"message": {"content": "hello"}}]})
        self.request_args = None
        self.closed = False

    def request(self, *args, **kwargs):
        self.request_args = (args, kwargs)

    def getresponse(self):
        return self.response

    def close(self):
        self.closed = True


class ChatProviderTests(unittest.TestCase):
    def test_openrouter_and_nvidia_are_fixed_https_hosts(self):
        for name, expected_host in (("openrouter", "openrouter.ai"), ("nvidia", "integrate.api.nvidia.com")):
            seen = {}

            def factory(host, *, _seen=seen, **kwargs):
                _seen["host"] = host
                return _Connection()

            provider = OpenAICompatibleChatProvider(name, "secret", "model", connection_factory=factory)
            self.assertEqual(provider.complete({"content": "hi"}), "hello")
            self.assertEqual(seen["host"], expected_host)

    def test_freellmapi_accepts_loopback_only(self):
        provider = OpenAICompatibleChatProvider("freellmapi", "key", "auto", base_url="http://127.0.0.1:3001/v1")
        self.assertEqual(provider.host, "127.0.0.1")
        self.assertEqual(provider.path, "/v1/chat/completions")
        with self.assertRaises(ValueError):
            OpenAICompatibleChatProvider("freellmapi", "key", "auto", base_url="http://example.com/v1")

    def test_gemini_uses_fixed_host_and_extracts_text(self):
        seen = {}

        def factory(host, **kwargs):
            seen["host"] = host
            return _Connection(response=_Response({"candidates": [{"content": {"parts": [{"text": "namaskaram"}]}}]}))

        provider = GeminiChatProvider("key", "gemini-flash", connection_factory=factory)
        self.assertEqual(provider.complete({"content": "hi"}), "namaskaram")
        self.assertEqual(seen["host"], "generativelanguage.googleapis.com")
        with self.assertRaises(ValueError):
            GeminiChatProvider("key", "../other")

    def test_local_llm_requires_loopback_and_sends_chat_request(self):
        seen = {}

        def factory(host, port, **kwargs):
            seen.update(host=host, port=port)
            return _Connection()

        provider = LocalLlamaServer("http://127.0.0.1:8080/v1/chat/completions", "tiny.gguf", connection_factory=factory)
        self.assertEqual(provider.complete({"content": "hello"}), "hello")
        self.assertEqual(seen, {"host": "127.0.0.1", "port": 8080})
        with self.assertRaises(ValueError):
            LocalLlamaServer("http://remote-host:8080/v1/chat/completions", "model")

    def test_presets_and_api_key_in_model_guard(self):
        for provider in ("gemini", "openrouter", "nvidia", "freellmapi"):
            self.assertTrue(CLOUD_MODEL_PRESETS.get(provider))
        self.assertTrue(looks_like_api_key("AIzaSyDummyKey1234567890"))
        self.assertTrue(looks_like_api_key("sk-or-v1-dummysecretkey123456"))
        self.assertTrue(looks_like_api_key("AQ.Ab8RN6LIPzby7nL7TJ0riYuCv6"))
        self.assertFalse(looks_like_api_key("gemini-2.5-flash"))
        self.assertFalse(looks_like_api_key("google/gemini-2.5-flash"))
        with self.assertRaises(ValueError):
            GeminiChatProvider("valid-key", "AIzaSyDummyKey1234567890")
        with self.assertRaises(ValueError):
            OpenAICompatibleChatProvider("openrouter", "valid-key", "sk-or-v1-dummysecretkey123456")

    def test_http_error_extracts_safe_reason_and_redacts_secrets(self):
        class _ErrResp:
            status = 401

            def read(self, _n=None):
                return json.dumps({
                    "error": {"message": "API key AIzaSySecret1234567890 is invalid"}
                }).encode()

        provider = GeminiChatProvider(
            "key",
            "gemini-2.5-flash",
            connection_factory=lambda *a, **kw: _Connection(response=_ErrResp()),
        )
        ok, detail, elapsed = probe_cloud_connection(provider)
        self.assertFalse(ok)
        self.assertGreaterEqual(elapsed, 0)
        self.assertIn("HTTP 401", detail)
        self.assertIn("[REDACTED_TOKEN]", detail)
        self.assertNotIn("AIzaSySecret1234567890", detail)

    def test_gemini_sends_system_instruction(self):
        captured = {}

        class _CapConn(_Connection):
            def request(self, method, path, body=None, headers=None):
                captured["body"] = json.loads(body.decode("utf-8"))

        provider = GeminiChatProvider(
            "key",
            "gemini-2.5-flash",
            connection_factory=lambda *a, **kw: _CapConn(
                response=_Response({"candidates": [{"content": {"parts": [{"text": "OK"}]}}]})
            ),
        )
        ok, detail, _ = probe_cloud_connection(provider)
        self.assertTrue(ok)
        self.assertIn("Connected", detail)
        self.assertIn("system_instruction", captured["body"])

    def test_openai_compatible_headers_inband_error_array_content_and_detail_error(self):
        captured = {}

        class _CapConn(_Connection):
            def request(self, method, path, body=None, headers=None):
                captured["body"] = json.loads(body.decode("utf-8"))
                captured["headers"] = dict(headers or {})

        # Array-of-parts content + OpenRouter headers + JARVIS system prompt
        provider = OpenAICompatibleChatProvider(
            "openrouter",
            "secret-key",
            "google/gemini-2.5-flash",
            connection_factory=lambda *a, **kw: _CapConn(
                response=_Response({"choices": [{"message": {"content": [{"type": "text", "text": "All systems ready."}]}}]})
            ),
        )
        self.assertEqual(provider.complete({"content": "status"}), "All systems ready.")
        self.assertIn("User-Agent", captured["headers"])
        self.assertIn("X-Title", captured["headers"])
        self.assertIn("spoken-friendly", captured["body"]["messages"][0]["content"])

        # HTTP 200 in-band error from OpenRouter
        err200 = OpenAICompatibleChatProvider(
            "openrouter",
            "secret-key",
            "google/gemini-2.5-flash",
            connection_factory=lambda *a, **kw: _Connection(
                response=_Response({"error": {"message": "Upstream provider overloaded"}})
            ),
        )
        with self.assertRaisesRegex(RuntimeError, "Upstream provider overloaded"):
            err200.complete({"content": "hi"})

        # FastAPI {"detail": "..."} error on 400
        class _DetailErr:
            status = 400

            def read(self, _n=None):
                return json.dumps({"detail": "Invalid model name"}).encode()

        err400 = OpenAICompatibleChatProvider(
            "freellmapi",
            "key",
            "auto",
            base_url="http://127.0.0.1:3001/v1",
            connection_factory=lambda *a, **kw: _Connection(response=_DetailErr()),
        )
        with self.assertRaisesRegex(RuntimeError, "Invalid model name"):
            err400.complete({"content": "hi"})


if __name__ == "__main__":
    unittest.main()
