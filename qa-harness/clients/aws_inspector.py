import json
import time
import boto3
from config import HarnessConfig


class AwsInspector:
    """
    Cliente de inspección e inyección sobre S3 y SQS (compatible con LocalStack y AWS Stage).
    """

    def __init__(self, cfg: HarnessConfig):
        session_kwargs = {"region_name": cfg.aws_region}
        if cfg.aws_endpoint_url:
            session_kwargs["endpoint_url"] = cfg.aws_endpoint_url
            session_kwargs["aws_access_key_id"] = "test"
            session_kwargs["aws_secret_access_key"] = "test"

        self.sqs = boto3.client("sqs", **session_kwargs)
        self.s3 = boto3.client("s3", **session_kwargs)
        self.cfg = cfg

    def get_queue_url(self, queue_name: str) -> str:
        return self.sqs.get_queue_url(QueueName=queue_name)["QueueUrl"]

    def purge_dlq(self) -> None:
        dlq_url = self.get_queue_url(self.cfg.sqs_dlq_name)
        try:
            self.sqs.purge_queue(QueueUrl=dlq_url)
        except Exception:
            # PurgeQueue puede tener cooldown de 60s; consumimos manualmente si falla
            self.drain_messages(dlq_url)

    def drain_messages(self, queue_url: str, max_batches: int = 10) -> list[dict]:
        collected = []
        for _ in range(max_batches):
            resp = self.sqs.receive_message(
                QueueUrl=queue_url,
                MaxNumberOfMessages=10,
                WaitTimeSeconds=1,
            )
            msgs = resp.get("Messages", [])
            if not msgs:
                break
            for m in msgs:
                collected.append(m)
                self.sqs.delete_message(
                    QueueUrl=queue_url, ReceiptHandle=m["ReceiptHandle"]
                )
        return collected

    def inject_poison_message(self, correlation_id: str) -> str:
        """
        Envía un evento S3 malformado / corrupto a la cola principal reading-imports-queue
        para forzar que el Worker falle 3 veces (maxReceiveCount = 3) y SQS lo mueva a la DLQ.
        """
        main_url = self.get_queue_url(self.cfg.sqs_main_queue_name)
        poison_payload = {
            "Records": [
                {
                    "eventSource": "aws:s3",
                    "eventName": "ObjectCreated:Put",
                    "s3": {
                        "bucket": {"name": self.cfg.s3_imports_bucket},
                        "object": {
                            "key": f"POISON_PILL_INVALID_KEY//{correlation_id}//corrupt.bin"
                        },
                    },
                }
            ],
            "poisonCorrelationId": correlation_id,
        }
        resp = self.sqs.send_message(
            QueueUrl=main_url,
            MessageBody=json.dumps(poison_payload),
        )
        return resp["MessageId"]

    def wait_for_message_in_dlq(
        self, correlation_id: str, timeout_seconds: float = 90.0
    ) -> dict | None:
        """
        Espera a que el mensaje corrupto aparezca en reading-imports-dlq tras agotar los reintentos.
        """
        dlq_url = self.get_queue_url(self.cfg.sqs_dlq_name)
        deadline = time.monotonic() + timeout_seconds

        while time.monotonic() < deadline:
            resp = self.sqs.receive_message(
                QueueUrl=dlq_url,
                MaxNumberOfMessages=10,
                WaitTimeSeconds=2,
                AttributeNames=["All"],
            )
            for msg in resp.get("Messages", []):
                body = msg.get("Body", "")
                if correlation_id in body:
                    return msg
            time.sleep(1.0)
        return None
