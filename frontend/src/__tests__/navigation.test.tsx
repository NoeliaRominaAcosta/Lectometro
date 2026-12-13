import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import '@testing-library/jest-dom/vitest';
import { App } from '../App';
import { MobileFooter } from '../components/layout/MobileFooter';

describe('Navegación Mobile Shell y Tabs Principales', () => {
  const validSession = {
    userId: '11111111-1111-1111-1111-111111111111',
    signedGuestId: '11111111-1111-1111-1111-111111111111.sig',
    token: 'h.p.s',
    expiresInSeconds: 2592000,
    expiresAt: new Date(Date.now() + 86_400_000).toISOString(),
  };

  beforeEach(() => {
    localStorage.clear();
    sessionStorage.clear();
    localStorage.setItem('rw_guest_session_v1', JSON.stringify(validSession));
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(
      new Response(JSON.stringify([]), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      })
    );
  });

  afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
  });

  it('renderiza el Home por defecto con header, banner blanco, bookcards y footer de 4 iconos', () => {
    render(<App />);

    expect(screen.getByRole('heading', { name: 'Home' })).toBeInTheDocument();
    expect(
      screen.getByRole('region', { name: /Banner principal/i })
    ).toBeInTheDocument();
    expect(screen.getAllByText('Burning Love')).toHaveLength(3);
    expect(screen.getByRole('button', { name: 'Home' })).toHaveAttribute(
      'aria-current',
      'page'
    );
  });

  it('navega al menú de Book_open (Wrapped + Importar CSV) y muestra el dropzone y alta manual', () => {
    render(<App />);

    fireEvent.click(
      screen.getByRole('button', { name: /Reading Wrapped e importar CSV/i })
    );

    expect(screen.getByRole('heading', { name: 'Wrapped' })).toBeInTheDocument();
    expect(
      screen.getByText(/Descubre tu personalidad lectora del/i)
    ).toBeInTheDocument();
    expect(
      screen.getByText(/Arrastra o sube tu historial de lectura/i)
    ).toBeInTheDocument();
    expect(
      screen.getByText(/¿Leíste un fanzine o edición local que no está en Goodreads\?/i)
    ).toBeInTheDocument();
  });

  it('navega al Catálogo comunitario al tocar los cuatro cuadrados del footer', async () => {
    render(<App />);

    fireEvent.click(
      screen.getByRole('button', { name: /Catálogo comunitario/i })
    );

    expect(
      screen.getByRole('heading', { name: 'Catálogo', level: 1 })
    ).toBeInTheDocument();
    expect(
      screen.getByPlaceholderText(/Buscar por título, autor o ISBN/i)
    ).toBeInTheDocument();
  });

  it('no dispara ninguna acción al presionar Home cuando ya estamos en Home', () => {
    const onSelectTab = vi.fn();
    render(<MobileFooter activeTab="HOME" onSelectTab={onSelectTab} />);

    fireEvent.click(screen.getByRole('button', { name: 'Home' }));
    expect(onSelectTab).not.toHaveBeenCalled();
  });
});
