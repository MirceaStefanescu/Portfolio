import pytest
from fastapi.testclient import TestClient

from app.main import app


@pytest.fixture
def client(tmp_path, monkeypatch):
    monkeypatch.setenv("ORDER_LIST_TOKEN", "test-only-order-list-token-0123456789")
    monkeypatch.setenv("DB_PATH", str(tmp_path / "test.db"))
    monkeypatch.setenv("KAFKA_ENABLED", "false")
    monkeypatch.setenv("RABBITMQ_ENABLED", "false")
    with TestClient(
        app, headers={"X-Order-List-Token": "test-only-order-list-token-0123456789"}
    ) as test_client:
        yield test_client
