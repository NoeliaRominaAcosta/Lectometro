import uuid
import pytest
from clients.aws_inspector import AwsInspector


@pytest.mark.dod4_dlq
def test_sqs_poison_pill_moves_to_dlq_after_3_retries(
    aws: AwsInspector,
):
    """
    DoD 4 — Prueba de Envenenamiento de Cola (DLQ):
    Enviar un evento corrupto a reading-imports-queue; tras 3 intentos fallidos
    (maxReceiveCount = 3), el mensaje debe desaparecer de la cola principal y
    alojarse automáticamente en reading-imports-dlq.
    """
    # 1. Limpiamos mensajes previos en la DLQ
    aws.purge_dlq()

    # 2. Inyectamos un evento corrupto con un identificador único de correlación
    correlation_id = f"poison-{uuid.uuid4()}"
    sent_message_id = aws.inject_poison_message(correlation_id)
    assert sent_message_id is not None

    # 3. Esperamos a que SQS reintente 3 veces y derive el mensaje a reading-imports-dlq
    dlq_msg = aws.wait_for_message_in_dlq(correlation_id, timeout_seconds=90.0)

    assert dlq_msg is not None, (
        f"El mensaje corrupto ({correlation_id}) no llegó a reading-imports-dlq tras el timeout"
    )
    receive_count = int(dlq_msg.get("Attributes", {}).get("ApproximateReceiveCount", "3"))
    assert receive_count >= 3, (
        f"El mensaje llegó a la DLQ con solo {receive_count} intentos (se esperaban >= 3)"
    )
