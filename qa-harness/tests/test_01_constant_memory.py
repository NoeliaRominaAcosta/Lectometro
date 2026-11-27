import pytest
from config import HarnessConfig
from clients.api_client import ReadingWrappedApiClient
from clients.infra_inspector import InfraInspector
from generators.csv_factory import generate_goodreads_csv


@pytest.mark.dod1_memory
def test_constant_memory_1000_books_streaming(
    cfg: HarnessConfig,
    api: ReadingWrappedApiClient,
    infra: InfraInspector,
    test_user_id: str,
):
    """
    DoD 1 — Prueba de Memoria Constante (Claim Check + Streaming):
    Subir un CSV de 1.000 libros con el contenedor de Spring Boot limitado a -Xmx256m de RAM
    sin producir OutOfMemoryError.
    """
    # 1. Generamos un CSV determinístico de 1.000 libros
    csv_payload = generate_goodreads_csv(
        num_books=1000,
        start_index=10_000,
        file_name="dod1_1000_books.csv",
    )

    # 2. Solicitamos Presigned URL (Claim Check)
    presigned_resp = api.request_presigned_url(test_user_id, csv_payload)
    assert presigned_resp.status_code == 201, f"Fallo al pedir Presigned URL: {presigned_resp.text}"
    body = presigned_resp.json()
    job_id = body["jobId"]
    upload_url = body["uploadUrl"]

    # 3. Subimos el CSV directamente a S3 (PUT binario)
    s3_resp = api.upload_csv_to_s3(upload_url, csv_payload.content_bytes)
    assert s3_resp.status_code in (200, 204), f"Fallo al subir a S3: {s3_resp.status_code}"

    # 4. Monitoreamos el Heap JVM mientras el Worker procesa las 1.000 filas por streaming
    heap_samples_mb: list[float] = []

    def sample_memory():
        heap_mb = infra.get_jvm_heap_used_mb()
        heap_samples_mb.append(heap_mb)
        assert heap_mb <= cfg.max_heap_mb_limit, (
            f"Violación de límite de memoria: Heap usado {heap_mb} MB > {cfg.max_heap_mb_limit} MB"
        )

    final_status = api.wait_for_job_completion(
        user_id=test_user_id,
        job_id=job_id,
        timeout_seconds=180.0,
        poll_interval=0.5,
        on_tick_callback=sample_memory,
    )

    # 5. Verificaciones finales
    assert infra.is_service_healthy(), "El contenedor Spring Boot cayó tras el procesamiento"
    assert final_status["status"] == "COMPLETED", f"Estado inesperado: {final_status}"
    assert final_status["processedRows"] == 1000
    assert final_status["failedRows"] == 0
    assert max(heap_samples_mb, default=0) <= cfg.max_heap_mb_limit
