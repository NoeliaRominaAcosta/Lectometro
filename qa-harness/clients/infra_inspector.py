import httpx
import psycopg
import redis
from config import HarnessConfig


class InfraInspector:
    """
    Inspector de infraestructura para verificar aserciones de caja blanca/gris:
    - Métricas de memoria JVM y estado del Circuit Breaker en Spring Boot Actuator.
    - Conteo exacto de filas e idempotencia en PostgreSQL.
    - Control de fallos simulados (HTTP 503) en WireMock para OpenLibrary.
    """

    def __init__(self, cfg: HarnessConfig):
        self.cfg = cfg
        self.http = httpx.Client(timeout=10.0)
        self.redis = redis.Redis.from_url(cfg.redis_url, decode_responses=True)

    # --- Spring Boot Actuator ---

    def get_jvm_heap_used_mb(self) -> float:
        """Consulta /actuator/metrics/jvm.memory.used?tag=area:heap y devuelve el uso en MB."""
        url = f"{self.cfg.actuator_base_url.rstrip('/')}/actuator/metrics/jvm.memory.used?tag=area:heap"
        resp = self.http.get(url)
        resp.raise_for_status()
        measurements = resp.json().get("measurements", [])
        bytes_used = measurements[0]["value"] if measurements else 0.0
        return round(bytes_used / (1024 * 1024), 2)

    def is_service_healthy(self) -> bool:
        url = f"{self.cfg.actuator_base_url.rstrip('/')}/actuator/health"
        resp = self.http.get(url)
        return resp.status_code == 200 and resp.json().get("status") == "UP"

    def get_circuit_breaker_state(self, instance_name: str = "openLibraryApi") -> str:
        """
        Obtiene el estado actual del Circuit Breaker ('CLOSED', 'OPEN', 'HALF_OPEN')
        desde /actuator/circuitbreakers.
        """
        url = f"{self.cfg.actuator_base_url.rstrip('/')}/actuator/circuitbreakers"
        resp = self.http.get(url)
        resp.raise_for_status()
        cbs = resp.json().get("circuitBreakers", {})
        return cbs.get(instance_name, {}).get("state", "UNKNOWN")

    # --- WireMock (Simulación de caída de OpenLibrary) ---

    def simulate_openlibrary_outage_503(self) -> None:
        """Configura WireMock para responder HTTP 503 en todas las rutas de OpenLibrary."""
        stub = {
            "priority": 1,
            "request": {"method": "GET", "urlPattern": "/.*"},
            "response": {
                "status": 503,
                "headers": {"Content-Type": "application/json"},
                "jsonBody": {"error": "Simulated OpenLibrary 503 Outage"},
            },
        }
        resp = self.http.post(f"{self.cfg.wiremock_admin_url}/mappings", json=stub)
        resp.raise_for_status()

    def reset_wiremock_stubs(self) -> None:
        """Restaura los stubs por defecto de WireMock."""
        self.http.post(f"{self.cfg.wiremock_admin_url}/mappings/reset")

    # --- PostgreSQL ---

    def count_user_reads(self, user_id: str) -> int:
        with psycopg.connect(self.cfg.postgres_dsn) as conn:
            with conn.cursor() as cur:
                cur.execute(
                    "SELECT COUNT(*) FROM user_reads WHERE user_id = %s",
                    (user_id,),
                )
                row = cur.fetchone()
                return int(row[0]) if row else 0

    def count_books_needing_enrichment(self) -> int:
        with psycopg.connect(self.cfg.postgres_dsn) as conn:
            with conn.cursor() as cur:
                cur.execute(
                    "SELECT COUNT(*) FROM books WHERE needs_enrichment = TRUE AND source = 'CSV_FALLBACK'"
                )
                row = cur.fetchone()
                return int(row[0]) if row else 0
