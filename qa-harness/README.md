# QA & Resilience Test Harness (Python) — Reading Wrapped

Suite automatizada en Python (`pytest` + `httpx` + `boto3` + `psycopg` + `redis`) diseñada para validar uno a uno los **4 Criterios de Aceptación (Definition of Done)** tanto en entorno **Local** (`Docker Compose` + `LocalStack` + `WireMock`) como en **Staging** (`AWS`).

## Estructura del Harness

```text
qa-harness/
├── config.py                        # Perfiles multi-entorno (HARNESS_ENV=local | stage)
├── requirements.txt                 # Dependencias de Python
├── pytest.ini                       # Configuración de pytest y markers DoD
├── run_harness.py                   # Runner secuencial paso a paso con tabla de reporte
├── generators/
│   └── csv_factory.py               # Generador determinístico de CSVs (1.000 libros, sin ISBN, corruptos)
├── clients/
│   ├── api_client.py                # Cliente HTTP (/api/v1) + subida directa PUT a S3
│   ├── aws_inspector.py             # Cliente boto3 para S3/SQS (inyección de Poison Pill y lectura DLQ)
│   └── infra_inspector.py           # Inspector de Actuator (JVM Heap, CircuitBreaker), WireMock y PostgreSQL
└── tests/
    ├── conftest.py                  # Fixtures compartidas por sesión y por test
    ├── test_01_constant_memory.py   # DoD 1: 1.000 libros en streaming con Heap <= 256 MB
    ├── test_02_double_idempotency.py# DoD 2: Peticiones concurrentes + re-subida N+2 (cero duplicados)
    ├── test_03_circuit_breaker.py   # DoD 3: Simulación 503 en OpenLibrary -> CB OPEN + Fallback < 3s
    └── test_04_dlq_poison_pill.py   # DoD 4: Mensaje corrupto -> 3 reintentos -> reading-imports-dlq
```

## Cómo Ejecutar

### 1. Instalar dependencias
```bash
cd qa-harness
pip install -r requirements.txt
```

### 2. Correr todos los casos uno a uno (Secuencial con reporte visual)
```bash
# Contra entorno Local (Docker Compose + LocalStack)
python run_harness.py --env local

# Contra entorno Staging
python run_harness.py --env stage
```

### 3. Correr un caso puntual
```bash
python run_harness.py --env local --only dod1_memory
python run_harness.py --env local --only dod2_idempotency
python run_harness.py --env local --only dod3_circuit_breaker
python run_harness.py --env local --only dod4_dlq
```
