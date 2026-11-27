from concurrent.futures import ThreadPoolExecutor
import pytest
from clients.api_client import ReadingWrappedApiClient
from clients.infra_inspector import InfraInspector
from generators.csv_factory import generate_goodreads_csv


@pytest.mark.dod2_idempotency
def test_double_idempotency_concurrent_and_delta_upsert(
    api: ReadingWrappedApiClient,
    infra: InfraInspector,
    test_user_id: str,
):
    """
    DoD 2 — Prueba de Idempotencia Doble:
    1. Ejecutar dos peticiones concurrentes con el mismo CSV (N = 25 libros).
    2. Re-subir el archivo modificado con 2 libros nuevos (N + 2 = 27 libros).
    3. La tabla user_reads debe contener exactamente N + 2 registros sin duplicados.
    """
    n_initial = 25
    csv_initial = generate_goodreads_csv(
        num_books=n_initial,
        start_index=20_000,
        file_name="dod2_initial_25.csv",
    )

    # --- FASE A: Dos peticiones concurrentes con el mismo archivo (mismo SHA-256) ---
    with ThreadPoolExecutor(max_workers=2) as pool:
        f1 = pool.submit(api.request_presigned_url, test_user_id, csv_initial)
        f2 = pool.submit(api.request_presigned_url, test_user_id, csv_initial)
        r1, r2 = f1.result(), f2.result()

    statuses = {r1.status_code, r2.status_code}
    # Al menos una debe ser 201 Created; la otra puede ser 409 Conflict (lock activo) o 201 con el mismo jobId
    assert 201 in statuses, f"Ninguna petición creó el job: {r1.status_code}, {r2.status_code}"

    primary_resp = r1 if r1.status_code == 201 else r2
    job_1_data = primary_resp.json()
    job_1_id = job_1_data["jobId"]

    # Subimos el archivo a S3 y esperamos que termine el primer lote de N libros
    s3_resp = api.upload_csv_to_s3(job_1_data["uploadUrl"], csv_initial.content_bytes)
    assert s3_resp.status_code in (200, 204)

    status_1 = api.wait_for_job_completion(test_user_id, job_1_id)
    assert status_1["status"] == "COMPLETED"
    assert infra.count_user_reads(test_user_id) == n_initial

    # --- FASE B: Re-subir el mismo CSV pero agregando 2 libros nuevos (N + 2 = 27) ---
    csv_modified = generate_goodreads_csv(
        num_books=n_initial + 2,
        start_index=20_000,  # Mantiene los primeros 25 idénticos + 2 nuevos al final
        file_name="dod2_modified_27.csv",
    )

    resp_mod = api.request_presigned_url(test_user_id, csv_modified)
    assert resp_mod.status_code == 201
    job_2_data = resp_mod.json()

    s3_resp_2 = api.upload_csv_to_s3(job_2_data["uploadUrl"], csv_modified.content_bytes)
    assert s3_resp_2.status_code in (200, 204)

    status_2 = api.wait_for_job_completion(test_user_id, job_2_data["jobId"])
    assert status_2["status"] == "COMPLETED"

    # --- ASERCIÓN CRÍTICA: Exactamente N + 2 registros en user_reads (Cero duplicados) ---
    total_in_db = infra.count_user_reads(test_user_id)
    assert total_in_db == n_initial + 2, (
        f"Se esperaban exactamente {n_initial + 2} lecturas en user_reads, pero hay {total_in_db}"
    )
