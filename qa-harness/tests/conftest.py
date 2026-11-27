import uuid
import pytest
from config import HarnessConfig, load_config
from clients.api_client import ReadingWrappedApiClient
from clients.aws_inspector import AwsInspector
from clients.infra_inspector import InfraInspector


@pytest.fixture(scope="session")
def cfg() -> HarnessConfig:
    return load_config()


@pytest.fixture(scope="session")
def api(cfg: HarnessConfig) -> ReadingWrappedApiClient:
    return ReadingWrappedApiClient(cfg.api_base_url)


@pytest.fixture(scope="session")
def aws(cfg: HarnessConfig) -> AwsInspector:
    return AwsInspector(cfg)


@pytest.fixture(scope="session")
def infra(cfg: HarnessConfig) -> InfraInspector:
    return InfraInspector(cfg)


@pytest.fixture()
def test_user_id() -> str:
    """Genera un UUID de usuario aislado por cada test."""
    return str(uuid.uuid4())
