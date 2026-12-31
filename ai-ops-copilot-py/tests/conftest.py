import secrets

import pytest


@pytest.fixture(autouse=True)
def configure_service_secret(monkeypatch):
    monkeypatch.setenv("LABFLOW_SIDECAR_SHARED_SECRET", secrets.token_hex(32))
    monkeypatch.setenv("LABFLOW_LLM_API_KEY", "")
    monkeypatch.setenv("LABFLOW_ADAPTER_MODE", "sandbox")
