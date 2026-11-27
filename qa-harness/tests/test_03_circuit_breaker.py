import time
import pytest
from clients.api_client import ReadingWrappedApiClient
from clients.infra_inspector import InfraInspector
from generators.csv_factory import generate_goodreads_csv


@pytest.mark.dod3_circuit_breaker
def test_openlibrary_outage_circuit_breaker_and_fast_fallback(
    api: ReadingWrappedApiClient,
    infra: InfraInspector,
    test_user_id: str,
):
    """
    DoD 3 — Prueba de Caída de Terceros (Circuit Breaker):
    Simular respuestas HTTP 503 con WireMock hacia OpenLibrary; tras 10 llamadas fallidas,
    el circuito debe abrirse (OPEN), completar la importación subsiguiente en menos de 3 segundos
    usando el Fallback y marcar needs_enrichment = true.
    """
    baseline_fallback_books = infra.count_books_needing_enrichment()

    try:
        # 1. Activamos caída 503 en el mock de OpenLibrary
        infra.simulate_openlibrary_outage_503()

        # 2. Subimos un primer lote de 15 libros nuevos para disparar las 10+ llamadas y abrir el circuito
        csv_warmup = generate_goodreads_csv(
            num_books=15,
            start_index=90_000,
            include_missing_isbn_ratio=0.0,
            file_name="dod3_cb_trip.csv",
        )
        r_warm = api.request_presigned_url(test_user_id, csv_warmup)
        assert r_warm.status_code == 201
        warm_job = r_warm.json()
        api.upload_csv_to_s3(warm_job["uploadUrl"], csv_warmup.content_bytes)
        api.wait_for_job_completion(test_user_id, warm_job["jobId"], timeout_seconds=90.0)

        # Verificamos que el Circuit Breaker haya transicionado a OPEN
        cb_state = infra.get_circuit_breaker_state("openLibraryApi")
        assert cb_state == "OPEN", f"Se esperaba Circuit Breaker en estado OPEN, pero está en {cb_state}"

        # 3. Con el circuito ABIERTO, subimos un nuevo CSV y medimos que termine en < 3 segundos
        csv_fast = generate_goodreads_csv(
            num_books=20,
            start_index=95_000,
            include_missing_isbn_ratio=0.0,
            file_name="dod3_cb_open_fast.csv",
        )
        r_fast = api.request_presigned_url(test_user_id, csv_fast)
        assert r_fast.status_code == 201
        fast_job = r_fast.json()

        start_ts = time.monotonic()
        api.upload_csv_to_s3(fast_job["uploadUrl"], csv_fast.content_bytes)
        status_fast = api.wait_for_job_completion(
            test_user_id, fast_job["jobId"], timeout_seconds=10.0, poll_interval=0.2
        )
        elapsed = time.monotonic() - start_ts

        # 4. Aserciones de degradación elegante y velocidad de Fallback
        assert status_fast["status"] == "COMPLETED"
        assert elapsed < 3.0, (
            f"Con Circuit Breaker OPEN el Fallback debía tardar < 3.0s, pero tardó {elapsed:.2f}s"
        )

        after_fallback_books = infra.count_books_needing_enrichment()
        assert after_fallback_books > baseline_fallback_books, (
            "Los libros procesados durante la caída no fueron marcados con needs_enrichment = true"
        )
    finally:
        # Restauramos WireMock para no afectar pruebas posteriores
        infra.reset_wiremock_stubs()
