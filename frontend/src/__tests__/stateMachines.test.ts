import { describe, it, expect } from 'vitest';
import {
  uploaderReducer,
  UploaderState,
} from '../components/uploader/CsvDropzone';
import { deckReducer, DeckState } from '../components/stories/StoryDeck';
import { WrappedPayload } from '../api/wrappedClient';

const mockWrapped: WrappedPayload = {
  userId: '11111111-1111-1111-1111-111111111111',
  year: 2026,
  shareToken: 'rw_2026_123456',
  summary: {
    totalBooks: 12,
    totalPages: 4200,
    averagePagesPerDay: 11.5,
    averageRatingGiven: 4.3,
  },
  seasonality: {
    topMonth: 'AUGUST',
    booksPerMonth: [1, 1, 1, 1, 1, 1, 1, 3, 1, 1, 0, 0],
    longestStreakMonths: 10,
  },
  preferences: {
    topGenres: [{ genre: 'Science Fiction', count: 7, percentage: 58.3 }],
    topAuthors: [{ author: 'Isaac Asimov', booksRead: 3, totalPages: 950 }],
  },
  archetype: {
    code: 'ECLECTIC_EXPLORER',
    title: 'Explorador Ecléctico',
    description: 'Navegaste por múltiples géneros.',
  },
};

describe('uploaderReducer (FSM de ingesta CSV)', () => {
  it('recorre el flujo completo IDLE -> HASH -> PRESIGNED -> S3 -> POLLING -> READY_SUCCESS', () => {
    const file = new File(['Title,Author\nDune,Frank Herbert'], 'export.csv', {
      type: 'text/csv',
    });

    let state: UploaderState = { phase: 'IDLE', sourceFormat: 'AUTO' };

    state = uploaderReducer(state, { type: 'SET_FORMAT', format: 'GOODREADS' });
    expect(state).toEqual({ phase: 'IDLE', sourceFormat: 'GOODREADS' });

    state = uploaderReducer(state, {
      type: 'START_HASH',
      file,
      format: 'GOODREADS',
    });
    expect(state.phase).toBe('COMPUTING_HASH');

    state = uploaderReducer(state, {
      type: 'HASH_READY',
      file,
      sha256: 'b'.repeat(64),
      format: 'GOODREADS',
    });
    expect(state.phase).toBe('REQUESTING_PRESIGNED_URL');

    state = uploaderReducer(state, {
      type: 'START_S3_UPLOAD',
      file,
      jobId: 'job-1',
    });
    expect(state.phase).toBe('UPLOADING_TO_S3');

    state = uploaderReducer(state, {
      type: 'START_POLLING',
      jobId: 'job-1',
      fileName: 'export.csv',
      resumedFromConflict: false,
    });
    expect(state.phase).toBe('POLLING_STATUS');

    state = uploaderReducer(state, {
      type: 'IMPORT_FINISHED',
      jobId: 'job-1',
      processedRows: 12,
      warnings: [],
    });
    expect(state).toEqual({
      phase: 'READY_SUCCESS',
      jobId: 'job-1',
      processedRows: 12,
    });
  });

  it('transiciona a READY_WITH_WARNINGS cuando existen filas omitidas y vuelve a IDLE con RESET', () => {
    const polling: UploaderState = {
      phase: 'POLLING_STATUS',
      jobId: 'job-2',
      fileName: 'goodreads.csv',
      resumedFromConflict: true,
    };

    const withWarnings = uploaderReducer(polling, {
      type: 'IMPORT_FINISHED',
      jobId: 'job-2',
      processedRows: 10,
      warnings: [
        { rowNumber: 4, rawIdentifier: 'ISBN-BAD', reason: 'Fecha inválida' },
      ],
    });
    expect(withWarnings.phase).toBe('READY_WITH_WARNINGS');

    const reset = uploaderReducer(withWarnings, { type: 'RESET' });
    expect(reset).toEqual({ phase: 'IDLE', sourceFormat: 'AUTO' });
  });
});

describe('deckReducer (FSM de StoryDeck)', () => {
  it('maneja carga, navegación, pausa/reanudación, exportación y refresco silencioso', () => {
    let state: DeckState = { phase: 'LOADING_DATA' };

    state = deckReducer(state, { type: 'LOADED', data: mockWrapped });
    expect(state.phase).toBe('PLAYING_SLIDE');
    if (state.phase === 'PLAYING_SLIDE') {
      expect(state.slideIndex).toBe(0);
    }

    state = deckReducer(state, { type: 'NEXT_SLIDE' });
    expect(state.phase).toBe('PLAYING_SLIDE');
    if (state.phase === 'PLAYING_SLIDE') {
      expect(state.slideIndex).toBe(1);
    }

    state = deckReducer(state, { type: 'PAUSE' });
    expect(state.phase).toBe('PAUSED_BY_HOLD');

    // REFRESH_DATA actualiza los datos sin alterar la diapositiva ni el estado actual
    const updatedWrapped: WrappedPayload = {
      ...mockWrapped,
      summary: { ...mockWrapped.summary, totalBooks: 13 },
    };
    state = deckReducer(state, { type: 'REFRESH_DATA', data: updatedWrapped });
    expect(state.phase).toBe('PAUSED_BY_HOLD');
    if (state.phase === 'PAUSED_BY_HOLD') {
      expect(state.slideIndex).toBe(1);
      expect(state.data.summary.totalBooks).toBe(13);
    }

    state = deckReducer(state, { type: 'RESUME' });
    expect(state.phase).toBe('PLAYING_SLIDE');

    state = deckReducer(state, { type: 'NEXT_SLIDE' });
    state = deckReducer(state, { type: 'NEXT_SLIDE' });
    expect(state.phase).toBe('FINISHED_DECK');

    state = deckReducer(state, { type: 'START_EXPORT' });
    expect(state.phase).toBe('GENERATING_SHARE_IMAGE');

    state = deckReducer(state, { type: 'FINISH_EXPORT' });
    expect(state.phase).toBe('FINISHED_DECK');

    state = deckReducer(state, { type: 'START_LOADING' });
    expect(state.phase).toBe('LOADING_DATA');
  });
});
