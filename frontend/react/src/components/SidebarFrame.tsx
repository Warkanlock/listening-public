import { useEffect, useRef, useState, type ReactNode } from "react";
import { RoomIcon } from "./RoomIcon";

export function SidebarFrame({ children }: { children: ReactNode }) {
  const [navOpen, setNavOpen] = useState(false);
  const sidebar = useRef<HTMLElement>(null);
  const navButton = useRef<HTMLButtonElement>(null);
  useEffect(() => {
    if (!navOpen) return;
    const closeOutside = (event: PointerEvent) => {
      if (event.target instanceof Node && !sidebar.current?.contains(event.target)) {
        setNavOpen(false);
      }
    };
    const closeOnEscape = (event: KeyboardEvent) => {
      if (event.key !== "Escape") return;
      setNavOpen(false);
      navButton.current?.focus({ preventScroll: true });
    };
    document.addEventListener("pointerdown", closeOutside);
    document.addEventListener("keydown", closeOnEscape);
    return () => {
      document.removeEventListener("pointerdown", closeOutside);
      document.removeEventListener("keydown", closeOnEscape);
    };
  }, [navOpen]);
  return (
    <aside ref={sidebar} className="sidebar" onBlur={event => {
      if (event.relatedTarget && !event.currentTarget.contains(event.relatedTarget)) setNavOpen(false);
    }}>
      <div className="brand" aria-label="Listening">
        <span className="brand-mark" aria-hidden="true">
          <i />
          <i />
          <i />
          <i />
        </span>
        <span>
          listening<span className="brand-dot">.</span>
        </span>
      </div>
      <button ref={navButton} className="mobile-menu" type="button" aria-expanded={navOpen}
        aria-controls="room-navigation" onClick={() => setNavOpen(!navOpen)}>
        Menu <span><RoomIcon name={navOpen ? "close" : "menu"} /></span>
      </button>
      <nav id="room-navigation" className="primary-nav" aria-label="Main" data-open={navOpen}
        onClick={() => {
          if (navOpen) {
            setNavOpen(false);
            navButton.current?.focus({ preventScroll: true });
          }
        }}>
        {children}
      </nav>
    </aside>
  );
}
