import React from 'react';
import homeIcon from '../../assets/icons/Home.svg';
import bookOpenIcon from '../../assets/icons/Book_open.svg';
import dashboardIcon from '../../assets/icons/darhboard.svg';
import userBoxIcon from '../../assets/icons/User_box.svg';

export type AppTab = 'HOME' | 'WRAPPED' | 'CATALOG' | 'PROFILE';

interface MobileFooterProps {
  activeTab: AppTab;
  onSelectTab: (tab: AppTab) => void;
}

const ActiveBookmarkBackdrop: React.FC = () => (
  <svg
    aria-hidden="true"
    width="36"
    height="46"
    viewBox="0 0 24 31"
    fill="none"
    className="pointer-events-none absolute -top-1 left-1/2 -translate-x-1/2"
  >
    <path
      d="M1 2C1 0.895431 1.89543 0 3 0H21C22.1046 0 23 0.895431 23 2V28.3255C23 29.9102 21.245 30.8654 19.9142 30.0051L13.0858 25.5908C12.425 25.1636 11.575 25.1636 10.9142 25.5908L4.0858 30.0051C2.75503 30.8654 1 29.9102 1 28.3255V2Z"
      fill="var(--color-neutral-80)"
    />
  </svg>
);

export const MobileFooter: React.FC<MobileFooterProps> = ({
  activeTab,
  onSelectTab,
}) => {
  const isHomeActive = activeTab === 'HOME';

  const handleTabClick = (tab: AppTab) => {
    if (tab === activeTab) return;
    onSelectTab(tab);
  };

  return (
    <nav
      aria-label="Navegación principal"
      className="sticky bottom-0 z-30 flex h-[73px] w-full shrink-0 items-center justify-around border-t border-brand-neutral-80 bg-brand-warning-focus px-6 shadow-[0_-2px_8px_rgba(0,0,0,0.06)]"
    >
      <button
        type="button"
        onClick={() => {
          if (isHomeActive) return;
          handleTabClick('HOME');
        }}
        aria-label="Home"
        aria-current={isHomeActive ? 'page' : undefined}
        className={`relative flex h-[48px] w-[48px] items-center justify-center transition ${
          isHomeActive
            ? 'cursor-default opacity-100'
            : 'cursor-pointer opacity-60 hover:opacity-90 active:scale-95'
        }`}
      >
        <img
          src={homeIcon}
          alt=""
          width={34}
          height={44}
          className="h-[44px] w-[34px] object-contain"
        />
      </button>

      <button
        type="button"
        onClick={() => handleTabClick('WRAPPED')}
        aria-label="Reading Wrapped e importar CSV"
        aria-current={activeTab === 'WRAPPED' ? 'page' : undefined}
        className={`relative flex h-[48px] w-[48px] items-center justify-center transition ${
          activeTab === 'WRAPPED'
            ? 'cursor-default opacity-100'
            : 'cursor-pointer opacity-70 hover:opacity-100 active:scale-95'
        }`}
      >
        {activeTab === 'WRAPPED' && <ActiveBookmarkBackdrop />}
        <img
          src={bookOpenIcon}
          alt=""
          width={36}
          height={36}
          className="relative z-10 h-[36px] w-[36px] object-contain"
        />
      </button>

      <button
        type="button"
        onClick={() => handleTabClick('CATALOG')}
        aria-label="Catálogo comunitario"
        aria-current={activeTab === 'CATALOG' ? 'page' : undefined}
        className={`relative flex h-[48px] w-[48px] items-center justify-center transition ${
          activeTab === 'CATALOG'
            ? 'cursor-default opacity-100'
            : 'cursor-pointer opacity-70 hover:opacity-100 active:scale-95'
        }`}
      >
        {activeTab === 'CATALOG' && <ActiveBookmarkBackdrop />}
        <img
          src={dashboardIcon}
          alt=""
          width={36}
          height={36}
          className="relative z-10 h-[36px] w-[36px] object-contain"
        />
      </button>

      <button
        type="button"
        onClick={() => handleTabClick('PROFILE')}
        aria-label="Perfil"
        aria-current={activeTab === 'PROFILE' ? 'page' : undefined}
        className={`relative flex h-[48px] w-[48px] items-center justify-center transition ${
          activeTab === 'PROFILE'
            ? 'cursor-default opacity-100'
            : 'cursor-pointer opacity-70 hover:opacity-100 active:scale-95'
        }`}
      >
        {activeTab === 'PROFILE' && <ActiveBookmarkBackdrop />}
        <img
          src={userBoxIcon}
          alt=""
          width={36}
          height={36}
          className="relative z-10 h-[36px] w-[36px] object-contain"
        />
      </button>
    </nav>
  );
};
