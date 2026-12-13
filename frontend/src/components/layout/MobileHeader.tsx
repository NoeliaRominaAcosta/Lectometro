import React from 'react';
import searchLightIcon from '../../assets/icons/Search_light.svg';
import ringLightIcon from '../../assets/icons/Ring_light.svg';

interface MobileHeaderProps {
  title: string;
  onSearchClick: () => void;
  onNotificationsClick: () => void;
}

export const MobileHeader: React.FC<MobileHeaderProps> = ({
  title,
  onSearchClick,
  onNotificationsClick,
}) => {
  return (
    <header className="sticky top-0 z-30 flex h-[55px] w-full shrink-0 items-center justify-between bg-brand-neutral-90 px-[25px]">
      <h1 className="font-sans text-[20px] font-bold leading-[22.5px] text-brand-gray-10">
        {title}
      </h1>

      <div className="flex items-center gap-[5px]">
        <button
          type="button"
          onClick={onSearchClick}
          aria-label="Buscar en el catálogo"
          className="flex h-[34px] w-[34px] items-center justify-center rounded-full transition hover:bg-brand-gray-10/15 active:scale-95"
        >
          <img
            src={searchLightIcon}
            alt=""
            width={28}
            height={28}
            className="h-[28px] w-[28px]"
          />
        </button>

        <button
          type="button"
          onClick={onNotificationsClick}
          aria-label="Notificaciones"
          className="flex h-[34px] w-[34px] items-center justify-center rounded-full transition hover:bg-brand-gray-10/15 active:scale-95"
        >
          <img
            src={ringLightIcon}
            alt=""
            width={28}
            height={28}
            className="h-[28px] w-[28px]"
          />
        </button>
      </div>
    </header>
  );
};
