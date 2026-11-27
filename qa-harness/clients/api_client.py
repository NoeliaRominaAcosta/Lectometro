import time
import httpx
from generators.csv_factory import GeneratedCsvPayload


class ReadingWrappedApiClient:
    def __init__(self, base_url: str, timeout: float = 15.0):
        self.base_url = base_url.rstrip("/")
        self.client = httpx.Client(base_url=self.base_url, timeout=timeout)

    def request_presigned_url(
        self,
        user_id: str,
        csv_payload: GeneratedCsvPayload,
        source_format: str = "GOODREADS",
    ) -> httpx.Response:
        """POST /api/v1/imports/presigned-url"""
        return self.client.post(
            "/api/v1/imports/presigned-url",
            headers={"X-User-Id": user_id},
            json={
                "fileName": csv_payload.file_name,
                "fileSha256": csv_payload.sha256_hex,
                "fileSizeBytes": len(csv_payload.content_bytes),
                "sourceFormat": source_format,
            },
        )

    def upload_csv_to_s3(self, upload_url: str, content_bytes: bytes) -> httpx.Response:
        """PUT binario directo hacia la Presigned URL de S3 (Claim Check Pattern)."""
        with httpx.Client(timeout=30.0) as s3_http:
            return s3_http.put(
                upload_url,
                content=content_bytes,
                headers={"Content-Type": "text/csv"},
            )

    def get_job_status(self, user_id: str, job_id: str) -> dict:
        """GET /api/v1/imports/{jobId}/status"""
        resp = self.client.get(
            f"/api/v1/imports/{job_id}/status",
            headers={"X-User-Id": user_id},
        )
        resp.raise_for_status()
        return resp.json()

    def wait_for_job_completion(
        self,
        user_id: str,
        job_id: str,
        timeout_seconds: float = 120.0,
        poll_interval: float = 1.0,
        on_tick_callback=None,
    ) -> dict:
        """
        Hace polling del estado del job hasta alcanzar un estado terminal
        (COMPLETED, PARTIAL_SUCCESS, FAILED) o agotar el timeout.
        Permite ejecutar un callback en cada iteración (ej. para muestrear memoria JVM).
        """
        deadline = time.monotonic() + timeout_seconds
        terminal_states = {"COMPLETED", "PARTIAL_SUCCESS", "FAILED"}

        while time.monotonic() < deadline:
            if on_tick_callback:
                on_tick_callback()

            status_data = self.get_job_status(user_id, job_id)
            if status_data.get("status") in terminal_states:
                return status_data

            time.sleep(poll_interval)

        raise TimeoutError(
            f"El job {job_id} no finalizó dentro de {timeout_seconds}s"
        )

    def get_wrapped(self, user_id: str, year: int) -> dict:
        """GET /api/v1/wrapped/{year}"""
        resp = self.client.get(
            f"/api/v1/wrapped/{year}",
            headers={"X-User-Id": user_id},
        )
        resp.raise_for_status()
        return resp.json()
