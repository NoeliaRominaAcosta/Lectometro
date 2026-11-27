import os
from dataclasses import dataclass
from dotenv import load_dotenv

load_dotenv()


@dataclass(frozen=True)
class HarnessConfig:
    env: str
    api_base_url: str
    actuator_base_url: str
    wiremock_admin_url: str
    aws_endpoint_url: str | None
    aws_region: str
    s3_imports_bucket: str
    sqs_main_queue_name: str
    sqs_dlq_name: str
    postgres_dsn: str
    redis_url: str
    max_heap_mb_limit: int = 256


def load_config() -> HarnessConfig:
    env = os.getenv("HARNESS_ENV", "local").lower()

    if env == "stage":
        return HarnessConfig(
            env="stage",
            api_base_url=os.getenv("STAGE_API_BASE_URL", "https://stage.lectometro.app"),
            actuator_base_url=os.getenv("STAGE_ACTUATOR_BASE_URL", "https://stage-internal.lectometro.app"),
            wiremock_admin_url=os.getenv("STAGE_WIREMOCK_ADMIN_URL", "http://wiremock.stage.internal:8089/__admin"),
            aws_endpoint_url=None,  # Usa AWS real en Stage mediante IAM / perfil configurado
            aws_region=os.getenv("AWS_REGION", "us-east-1"),
            s3_imports_bucket=os.getenv("S3_IMPORTS_BUCKET", "reading-wrapped-imports-stage"),
            sqs_main_queue_name=os.getenv("SQS_MAIN_QUEUE", "reading-imports-queue"),
            sqs_dlq_name=os.getenv("SQS_DLQ_QUEUE", "reading-imports-dlq"),
            postgres_dsn=os.getenv(
                "STAGE_POSTGRES_DSN",
                "postgresql://postgres:postgres@stage-db.internal:5432/readingwrapped",
            ),
            redis_url=os.getenv("STAGE_REDIS_URL", "redis://stage-redis.internal:6379/0"),
            max_heap_mb_limit=int(os.getenv("MAX_HEAP_MB_LIMIT", "256")),
        )

    # Default: entorno local (Docker Compose + LocalStack + WireMock)
    return HarnessConfig(
        env="local",
        api_base_url=os.getenv("LOCAL_API_BASE_URL", "http://localhost:8080"),
        actuator_base_url=os.getenv("LOCAL_ACTUATOR_BASE_URL", "http://localhost:8080"),
        wiremock_admin_url=os.getenv("LOCAL_WIREMOCK_ADMIN_URL", "http://localhost:8089/__admin"),
        aws_endpoint_url=os.getenv("LOCALSTACK_ENDPOINT", "http://localhost:4566"),
        aws_region=os.getenv("AWS_REGION", "us-east-1"),
        s3_imports_bucket=os.getenv("S3_IMPORTS_BUCKET", "reading-wrapped-imports"),
        sqs_main_queue_name=os.getenv("SQS_MAIN_QUEUE", "reading-imports-queue"),
        sqs_dlq_name=os.getenv("SQS_DLQ_QUEUE", "reading-imports-dlq"),
        postgres_dsn=os.getenv(
            "LOCAL_POSTGRES_DSN",
            "postgresql://postgres:secreto@localhost:5432/mi_db",
        ),
        redis_url=os.getenv("LOCAL_REDIS_URL", "redis://localhost:6379/0"),
        max_heap_mb_limit=int(os.getenv("MAX_HEAP_MB_LIMIT", "256")),
    )
