from __future__ import annotations

import os
from typing import Any


class CredentialSecretStore:
    """OS credential-store adapter. Secret values never enter settings or logs."""

    def __init__(self, *, backend: Any | None = None, service_name: str = "AIRA"):
        self.service_name = service_name
        if backend is None:
            try:
                import keyring
            except ImportError as exc:
                raise RuntimeError('Install OS credential storage with: pip install -e ".[secrets]"') from exc
            backend = keyring
            selected = keyring.get_keyring()
            module = type(selected).__module__
            cls_name = type(selected).__name__.casefold()
            chained = getattr(selected, "backends", ()) if module == "keyring.backends.chainer" else ()
            is_windows_vault = os.name == "nt" and (
                module.startswith("keyring.backends.Windows")
                or any(type(b).__module__.startswith("keyring.backends.Windows") for b in chained)
            )
            is_plaintext = "plaintext" in module.casefold() or "plaintext" in cls_name or "null" in cls_name
            if getattr(selected, "priority", 0) <= 0 or is_plaintext or (os.name == "nt" and not is_windows_vault):
                raise RuntimeError("No secure OS credential store is available; cloud setup is disabled.")
        self.backend = backend

    def set(self, name: str, secret: str) -> None:
        if not name or not name.strip() or not secret or not secret.strip():
            raise ValueError("Credential name and secret are required.")
        self.backend.set_password(self.service_name, name.strip(), secret.strip())

    def get(self, name: str) -> str | None:
        return self.backend.get_password(self.service_name, name.strip())

    def delete(self, name: str) -> None:
        try:
            self.backend.delete_password(self.service_name, name.strip())
        except Exception as exc:
            # Keyring implementations use different not-found exceptions.
            if type(exc).__name__ not in {"PasswordDeleteError", "KeyError"}:
                raise
