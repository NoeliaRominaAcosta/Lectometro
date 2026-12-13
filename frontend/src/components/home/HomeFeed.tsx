import React, { useState } from 'react';
import { Heart } from 'lucide-react';
import bannerImage from '../../assets/icons/banner.svg';
import bookCoverExample from '../../assets/icons/bookcoverexample.svg';
import bookOpenDuotoneIcon from '../../assets/icons/Book_open_duotone.svg';
import starFilledIcon from '../../assets/icons/Star_duotone.svg';
import starEmptyIcon from '../../assets/icons/Star_duotone_empty.svg';

interface FeedCardItem {
  id: string;
  userName: string;
  variant: 'reading' | 'rated';
  statusText: string;
  bookTitle: string;
  bookAuthor: string;
  rating?: number;
}

const INITIAL_FEED_ITEMS: FeedCardItem[] = [
  {
    id: 'card-1',
    userName: 'M I RI A M ☁️',
    variant: 'reading',
    statusText: 'is currently reading',
    bookTitle: 'Burning Love',
    bookAuthor: 'by Berta Martin Collado',
  },
  {
    id: 'card-2',
    userName: 'M I RI A M ☁️',
    variant: 'rated',
    statusText: 'rated a book',
    bookTitle: 'Burning Love',
    bookAuthor: 'by Berta Martin Collado',
    rating: 4,
  },
  {
    id: 'card-3',
    userName: 'M I RI A M ☁️',
    variant: 'reading',
    statusText: 'is currently reading',
    bookTitle: 'Burning Love',
    bookAuthor: 'by Berta Martin Collado',
  },
];

export const HomeFeed: React.FC = () => {
  const [likedIds, setLikedIds] = useState<Record<string, boolean>>({});
  const [savedIds, setSavedIds] = useState<Record<string, boolean>>({});

  const toggleLike = (id: string) => {
    setLikedIds((prev) => ({ ...prev, [id]: !prev[id] }));
  };

  const toggleSaved = (id: string) => {
    setSavedIds((prev) => ({ ...prev, [id]: !prev[id] }));
  };

  return (
    <div className="flex flex-col gap-[12px] px-[6px] pb-5 pt-[11px]">
      {/* Banner principal */}
      <section
        aria-label="Banner principal"
        className="mx-[6px] overflow-hidden rounded-[10px] bg-brand-gray-10 shadow-brand-2"
      >
        <img
          src={bannerImage}
          alt="2026 Goodreads Award Winners"
          width={391}
          height={251}
          className="block h-auto w-full"
        />
      </section>

      {/* Feed de Book Cards */}
      <div className="flex flex-col gap-[12px]">
        {INITIAL_FEED_ITEMS.map((item) => {
          const isLiked = Boolean(likedIds[item.id]);
          const isSaved = Boolean(savedIds[item.id]);

          return (
            <article
              key={item.id}
              className="rounded-[7.5px] bg-brand-gray-10 px-[17px] pb-[14px] pt-[10px] shadow-[0_5px_5px_rgba(0,0,0,0.25)]"
            >
              {/* Header de la card: avatar + usuario + estado */}
              <div className="flex items-center gap-[10px]">
                {/* Avatar placeholder en blanco */}
                <div
                  aria-hidden="true"
                  className="h-[34px] w-[34px] shrink-0 rounded-full border border-brand-warning-focus bg-brand-gray-10"
                />

                <div className="flex min-w-0 flex-wrap items-center gap-x-[12px] gap-y-0.5">
                  <span className="font-sans text-[13.7px] font-bold leading-[17.5px] text-brand-success-main">
                    {item.userName}
                  </span>
                  <span className="font-sans text-[14.9px] leading-[22px] text-brand-gray-100 underline decoration-solid underline-offset-2">
                    {item.statusText}
                  </span>
                  {item.variant === 'rated' && (
                    <Heart
                      className="h-[17px] w-[17px] shrink-0 text-brand-line-icon"
                      fill="var(--color-warning-focus)"
                      strokeWidth={1.7}
                      aria-hidden="true"
                    />
                  )}
                </div>
              </div>

              {/* Cuerpo de la card: portada + info del libro */}
              <div className="mt-[8px] flex items-start gap-[13px] pl-[44px]">
                <img
                  src={bookCoverExample}
                  alt={`Portada de ${item.bookTitle}`}
                  width={65}
                  height={91}
                  className="h-[91px] w-[65px] shrink-0 rounded-[2px] object-cover"
                />

                <div className="flex min-w-0 flex-1 flex-col items-start">
                  <h2 className="font-serif text-[17.4px] font-normal leading-[26px] text-brand-gray-100">
                    {item.bookTitle}
                  </h2>
                  <p className="font-sans text-[12.4px] leading-[22px] text-brand-muted-text">
                    {item.bookAuthor}
                  </p>

                  {item.variant === 'reading' ? (
                    <button
                      type="button"
                      onClick={() => toggleSaved(item.id)}
                      className="mt-[8px] inline-flex h-[32.5px] items-center overflow-hidden rounded-[4px] bg-brand-success-pressed text-brand-cream transition hover:bg-brand-success-main active:scale-[0.98]"
                    >
                      <span className="px-[10px] font-sans text-[12.15px] leading-[18px]">
                        {isSaved ? 'Saved' : 'Want to Read'}
                      </span>
                      <span
                        aria-hidden="true"
                        className="h-full w-[1px] bg-brand-cream/35"
                      />
                      <span className="flex items-center justify-center px-[8px]">
                        <img
                          src={bookOpenDuotoneIcon}
                          alt=""
                          width={21}
                          height={18}
                          className="h-[18px] w-[21px]"
                        />
                      </span>
                    </button>
                  ) : (
                    <div className="mt-[2px] flex flex-col items-start gap-[4px]">
                      <button
                        type="button"
                        className="font-sans text-[12px] leading-[15px] text-brand-neutral-100 hover:underline"
                      >
                        View review
                      </button>

                      <div
                        className="flex items-center gap-[1px]"
                        aria-label={`Calificación: ${item.rating ?? 0} de 5 estrellas`}
                      >
                        {Array.from({ length: 5 }, (_, idx) => {
                          const isFilled = idx < (item.rating ?? 0);
                          return (
                            <img
                              key={idx}
                              src={isFilled ? starFilledIcon : starEmptyIcon}
                              alt=""
                              width={21}
                              height={22}
                              className="h-[22px] w-[21px]"
                            />
                          );
                        })}
                      </div>
                    </div>
                  )}
                </div>
              </div>

              {/* Acciones inferiores: Like / Comment */}
              <div className="mt-[10px] flex items-center gap-[18px] pl-[44px]">
                <button
                  type="button"
                  onClick={() => toggleLike(item.id)}
                  className={`font-sans text-[13.7px] leading-[17.4px] transition hover:underline ${
                    isLiked
                      ? 'font-bold text-brand-success-main'
                      : 'text-brand-neutral-100'
                  }`}
                >
                  {isLiked ? 'Liked' : 'Like'}
                </button>
                <button
                  type="button"
                  className="font-sans text-[13.7px] leading-[17.4px] text-brand-neutral-100 transition hover:underline"
                >
                  Comment
                </button>
              </div>
            </article>
          );
        })}
      </div>
    </div>
  );
};
