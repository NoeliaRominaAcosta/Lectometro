#!/usr/bin/env python3
"""
Runner Secuencial del Harness de Pruebas Automatizadas (Definition of Done).
Permite correr los 4 escenarios de estrés y resiliencia uno a uno en 'local' o 'stage'.

Uso:
  python run_harness.py --env local
  python run_harness.py --env stage --only dod3_circuit_breaker
"""

import argparse
import os
import time
import pytest
from rich.console import Console
from rich.table import Table
from rich.panel import Panel

console = Console()

DOD_SCENARIOS = [
    (
        "DoD 1",
        "dod1_memory",
        "Memoria Constante (1.000 libros por Streaming con Heap <= 256MB)",
        "tests/test_01_constant_memory.py",
    ),
    (
        "DoD 2",
        "dod2_idempotency",
        "Idempotencia Doble (Concurrencia SHA-256 + Re-subida N+2 sin duplicados)",
        "tests/test_02_double_idempotency.py",
    ),
    (
        "DoD 3",
        "dod3_circuit_breaker",
        "Caída de Terceros (OpenLibrary 503 -> Circuit Breaker OPEN + Fallback < 3s)",
        "tests/test_03_circuit_breaker.py",
    ),
    (
        "DoD 4",
        "dod4_dlq",
        "Envenenamiento de Cola (Evento corrupto -> 3 reintentos -> DLQ)",
        "tests/test_04_dlq_poison_pill.py",
    ),
]


def main() -> int:
    parser = argparse.ArgumentParser(description="Harness Automatizado DoD — Reading Wrapped")
    parser.add_argument(
        "--env",
        choices=["local", "stage"],
        default=os.getenv("HARNESS_ENV", "local"),
        help="Entorno objetivo: 'local' (Docker/LocalStack) o 'stage' (AWS Staging)",
    )
    parser.add_argument(
        "--only",
        choices=[m for _, m, _, _ in DOD_SCENARIOS],
        default=None,
        help="Ejecutar únicamente un caso específico por su marker",
    )
    parser.add_argument(
        "--stop-on-fail",
        action="store_true",
        help="Detener la ejecución secuencial si falla un escenario",
    )
    args = parser.parse_args()

    os.environ["HARNESS_ENV"] = args.env

    console.print(
        Panel.fit(
            f"[bold cyan]Reading Wrapped — QA & Resilience Test Harness[/bold cyan]\n"
            f"Entorno objetivo: [bold yellow]{args.env.upper()}[/bold yellow]",
            border_style="cyan",
        )
    )

    scenarios = [
        s for s in DOD_SCENARIOS if args.only is None or s[1] == args.only
    ]

    results = []
    overall_exit = 0

    for code, marker, description, test_file in scenarios:
        console.rule(f"[bold]{code}: {description}[/bold]")
        start = time.monotonic()
        exit_code = pytest.main([test_file, "-m", marker, "-v", "-s"])
        elapsed = time.monotonic() - start

        passed = exit_code == 0
        results.append((code, marker, description, passed, elapsed))

        if not passed:
            overall_exit = 1
            if args.stop_on_fail:
                console.print(f"[bold red]Deteniendo ejecución por fallo en {code}.[/bold red]")
                break

    # Tabla resumen final
    table = Table(title=f"Resumen Definition of Done ({args.env.upper()})")
    table.add_column("ID", style="bold")
    table.add_column("Marker", style="dim")
    table.add_column("Escenario de Resiliencia / Estrés")
    table.add_column("Estado", justify="center")
    table.add_column("Tiempo", justify="right")

    for code, marker, desc, passed, elapsed in results:
        badge = "[bold green]PASS[/bold green]" if passed else "[bold red]FAIL[/bold red]"
        table.add_row(code, marker, desc, badge, f"{elapsed:.2f}s")

    console.print()
    console.print(table)
    return overall_exit


if __name__ == "__main__":
    raise SystemExit(main())
