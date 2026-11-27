import csv
import hashlib
import io
from dataclasses import dataclass


@dataclass
class GeneratedCsvPayload:
    file_name: str
    content_bytes: bytes
    sha256_hex: str
    row_count: int


GOODREADS_HEADERS = [
    "Book Id",
    "Title",
    "Author",
    "ISBN",
    "ISBN13",
    "My Rating",
    "Average Rating",
    "Publisher",
    "Binding",
    "Number of Pages",
    "Year Published",
    "Original Publication Year",
    "Date Read",
    "Date Added",
    "Exclusive Shelf",
]


def generate_goodreads_csv(
    num_books: int,
    start_index: int = 1,
    year: int = 2026,
    include_missing_isbn_ratio: float = 0.15,
    corrupt_rows: list[int] | None = None,
    file_name: str = "goodreads_export.csv",
) -> GeneratedCsvPayload:
    """
    Genera un CSV con formato oficial de exportación de Goodreads:
    - Incluye ISBN13 con formato ="978..." propio de Goodreads.
    - Incluye un porcentaje configurable de libros sin ISBN (para probar SYNTH-*).
    - Permite inyectar filas corruptas en índices específicos (para probar PARTIAL_SUCCESS).
    """
    corrupt_set = set(corrupt_rows or [])
    buffer = io.StringIO()
    writer = csv.writer(buffer, lineterminator="\n")
    writer.writerow(GOODREADS_HEADERS)

    authors = [
        "Isaac Asimov",
        "Ursula K. Le Guin",
        "Brandon Sanderson",
        "Mariana Enriquez",
        "Jorge Luis Borges",
        "octavia Butler",
        "Frank Herbert",
        "Ted Chiang",
    ]

    for offset in range(num_books):
        idx = start_index + offset
        book_id = 100000 + idx
        title = f"Libro de Prueba #{idx}: Crónicas del Lectómetro"
        author = authors[idx % len(authors)]
        month = (idx % 12) + 1
        day = (idx % 28) + 1
        pages = 180 + ((idx * 37) % 650)
        rating = (idx % 5) + 1

        # ¿Es una fila intencionalmente corrupta?
        if (offset + 1) in corrupt_set:
            isbn13_formatted = '="ISBN-CORRUPTO-99"'
            date_read = f"{year}/99/99"  # Fecha inválida
        else:
            # Simula porcentaje de libros sin ISBN (ediciones indie / Kindle)
            if include_missing_isbn_ratio > 0 and (offset % int(1 / include_missing_isbn_ratio) == 0):
                isbn13_formatted = '=""'
            else:
                isbn_body = f"978{idx:010d}"[:13]
                isbn13_formatted = f'="{isbn_body}"'
            date_read = f"{year}/{month:02d}/{day:02d}"

        writer.writerow(
            [
                str(book_id),
                title,
                author,
                '=""',
                isbn13_formatted,
                str(rating),
                "4.12",
                "Editorial Prueba",
                "Paperback",
                str(pages),
                str(year - 2),
                str(year - 5),
                date_read,
                f"{year}/01/01",
                "read",
            ]
        )

    content_bytes = buffer.getvalue().encode("utf-8")
    sha256_hex = hashlib.sha256(content_bytes).hexdigest()

    return GeneratedCsvPayload(
        file_name=file_name,
        content_bytes=content_bytes,
        sha256_hex=sha256_hex,
        row_count=num_books,
    )
